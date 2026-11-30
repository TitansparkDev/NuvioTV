package com.nuvio.tv.ui.screens.player

import androidx.media3.exoplayer.SeekParameters
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal fun shouldReadMpvChapters(
    fromRequestedMedia: Boolean,
    chaptersStreamUrl: String?,
    currentStreamUrl: String,
    hasSkipDetectionChapters: Boolean,
    showChapters: Boolean,
    hasUiChapters: Boolean
): Boolean {
    if (!fromRequestedMedia) return false
    if (chaptersStreamUrl == currentStreamUrl &&
        hasSkipDetectionChapters &&
        (!showChapters || hasUiChapters)
    ) {
        return false
    }
    return true
}

/**
 * mpv lists the chapters itself; they come with the file, so once read for a stream they are kept.
 * They always feed skip intro, and reach the UI only while the chapters setting is on, the same as
 * on ExoPlayer. Observed via `chapter-list` (and marked stale on first frame) and guarded by
 * [NuvioMpvSurfaceView.isPositionFromRequestedMedia] so an outgoing episode's chapters are never
 * stamped onto the next episode during an in-place `loadfile replace`.
 */
internal fun PlayerRuntimeController.refreshMpvChapters(view: NuvioMpvSurfaceView) {
    val fromRequestedMedia = view.isPositionFromRequestedMedia()
    val showChapters = _uiState.value.chaptersEnabled
    if (!shouldReadMpvChapters(
            fromRequestedMedia = fromRequestedMedia,
            chaptersStreamUrl = mpvChaptersStreamUrl,
            currentStreamUrl = currentStreamUrl,
            hasSkipDetectionChapters = skipDetectionChapters.isNotEmpty(),
            showChapters = showChapters,
            hasUiChapters = _uiState.value.chapters.isNotEmpty()
        )
    ) {
        if (fromRequestedMedia) {
            mpvChapterRefreshGate.onRefreshStarted()
        }
        return
    }
    mpvChapterRefreshGate.onRefreshStarted()
    val chapters = PlayerChapters.normalize(view.readChapters())
    if (chapters.isEmpty()) return
    mpvChaptersStreamUrl = currentStreamUrl
    if (showChapters) _uiState.update { it.copy(chapters = chapters) }
    onChaptersLoaded(chapters)
}

/**
 * Exact on both engines: a keyframe seek can land before the chapter start, and "next" would then
 * keep returning to the same chapter. On mpv, setting the position seeks to a keyframe when the
 * file was loaded with `hr-seek=no` (the Hi10P software fallback), so chapters ask for an exact seek.
 */
internal fun PlayerRuntimeController.seekToChapter(startMs: Long) {
    if (_playbackTimeline.value.isLive) return
    pendingPreviewSeekPosition = null
    seekPlaybackTo(startMs, SeekParameters.EXACT, exact = true)
    updatePlaybackTimeline(currentPosition = startMs)
    scheduleProgressSyncAfterSeek()
    if (_uiState.value.showControls) {
        showControlsTemporarily()
    } else {
        showSeekOverlayTemporarily()
    }
}

internal fun PlayerRuntimeController.showChaptersPanel() {
    if (_uiState.value.chapters.isEmpty()) return
    hideControlsJob?.cancel()
    _uiState.update {
        it.copy(
            showChaptersPanel = true,
            showControls = true,
            showAudioOverlay = false,
            showSubtitleOverlay = false,
            showSubtitleStylePanel = false,
            showSubtitleTimingDialog = false,
            showSpeedDialog = false,
            showMoreDialog = false
        )
    }
}

internal fun PlayerRuntimeController.dismissChaptersPanel() {
    _uiState.update { it.copy(showChaptersPanel = false) }
    scheduleHideControls()
}

internal enum class ExoChapterContainer { MATROSKA, MP4 }

private val MATROSKA_MIME_TYPES = setOf("video/x-matroska", "video/webm")
private val MP4_MIME_TYPES = setOf("video/mp4", "audio/mp4", "video/quicktime", "video/x-m4v")
private val MP4_EXTENSIONS = setOf("mp4", "mov", "m4v")
private val MANIFEST_EXTENSIONS = setOf("m3u8", "mpd")

/**
 * Which chapter loader suits the playing stream, or null for none. [containerMime] is what ExoPlayer
 * found in the file; while it is unknown, the filename or URL extension picks MP4, else Matroska
 * (whose loader gives nothing for any other file).
 */
internal fun exoChapterContainer(containerMime: String?, url: String, filename: String?): ExoChapterContainer? {
    fun extension(name: String) = name.substringAfterLast('/').substringAfterLast('.', "").lowercase()
    val urlExtension = extension(url.substringBefore('?').substringBefore('#'))
    // HLS and DASH segments can be MP4 themselves, but the manifest URL is not a file with chapters.
    if (urlExtension in MANIFEST_EXTENSIONS) return null
    return when (containerMime) {
        in MATROSKA_MIME_TYPES -> ExoChapterContainer.MATROSKA
        in MP4_MIME_TYPES -> ExoChapterContainer.MP4
        null -> {
            val isMp4 = urlExtension in MP4_EXTENSIONS ||
                filename?.let { extension(it) in MP4_EXTENSIONS } == true
            if (isMp4) ExoChapterContainer.MP4 else ExoChapterContainer.MATROSKA
        }
        else -> null
    }
}

/**
 * ExoPlayer does not read Matroska or MP4 chapters, so they are read from the file once its first
 * frame is shown. Chapters are loaded when the chapters UI is enabled OR skip intro is enabled,
 * and only for Matroska and MP4/MOV/M4V streams.
 */
internal fun PlayerRuntimeController.loadExoChapters() {
    exoChapterLoadJob?.cancel()
    if (isUsingMpvEngine() || _playbackTimeline.value.isLive) return
    val url = currentStreamUrl
    val headers = currentHeaders
    val filename = currentFilename
    exoChapterLoadJob = scope.launch {
        val settings = playerSettingsDataStore.playerSettings.first()
        if (!settings.exoChaptersEnabled && !skipIntroEnabled) return@launch
        // Only probe containers that have a loader, to avoid extra HTTP requests for other formats.
        val containerMime = _exoPlayer?.videoFormat?.containerMimeType
        val chapters = when (exoChapterContainer(containerMime, url, filename)) {
            ExoChapterContainer.MATROSKA -> MatroskaChapterLoader.load(url, headers)
            ExoChapterContainer.MP4 -> Mp4ChapterLoader.load(url, headers)
            null -> return@launch
        }
        if (chapters.isEmpty() || isUsingMpvEngine() || currentStreamUrl != url) return@launch
        if (settings.exoChaptersEnabled) {
            _uiState.update { it.copy(chapters = chapters) }
        }
        onChaptersLoaded(chapters)
    }
}

/**
 * Store raw chapters for skip detection (independent of UI list) and compute intervals
 * if duration is already known. The raw chapters are kept so they survive the UI list
 * being cleared (e.g. chapters panel off on Exo) and can be recomputed when skip intro
 * is toggled on or the duration becomes available.
 */
private fun PlayerRuntimeController.onChaptersLoaded(chapters: List<PlayerChapter>) {
    skipDetectionChapters = chapters
    skipChaptersComputedForDuration = 0L
    if (skipIntroEnabled) {
        tryComputeChapterSkipIntervals()
    }
}

/**
 * Compute chapter skip intervals if the duration is known and we haven't already done so
 * for this stream at this duration. Sets a flag to avoid re-running regexes on every tick.
 */
private fun PlayerRuntimeController.tryComputeChapterSkipIntervals(): Boolean {
    val chapters = skipDetectionChapters.takeIf { it.size >= 2 } ?: return false
    val durationMs = _playbackTimeline.value.duration.takeIf { it > 0L } ?: return false
    if (skipChaptersComputedForDuration == durationMs) return false
    skipChaptersComputedForDuration = durationMs
    chapterSkipIntervals = ChapterSkipIntervals.fromChapters(chapters, durationMs)
    recomputeMergedSkipIntervals()
    return true
}

/**
 * Called from the playback tick. Retries chapter interval computation once the duration
 * becomes known, then stops. Guarded by skipIntroEnabled.
 */
internal fun PlayerRuntimeController.recomputeChapterSkipIntervalsIfNeeded() {
    if (!skipIntroEnabled) return
    if (skipChaptersComputedForDuration > 0L) return // already computed for this stream
    tryComputeChapterSkipIntervals()
}

internal fun PlayerRuntimeController.clearChapterSkipState() {
    exoChapterLoadJob?.cancel()
    exoChapterLoadJob = null
    mpvChaptersStreamUrl = null
    skipDetectionChapters = emptyList()
    chapterSkipIntervals = emptyList()
    skipChaptersComputedForDuration = 0L
}
