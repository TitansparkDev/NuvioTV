// Adapted from NuvioMobile-Enhanced (GPL-3.0), composeApp/src/androidMain/kotlin/com/nuvio/app/features/player/bluray/BlurayMediaSources.kt
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player.bluray

import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.SubtitleParser
import com.nuvio.tv.ui.screens.player.BdavM2tsDataSourceFactory

internal object BlurayMediaSources {
    private const val PLAYLIST_CLIP_PLACEHOLDER_MS = 60_000L

    /** An http(s) stream whose filename or path ends in `.iso`. */
    fun isIsoStream(url: String, filename: String?): Boolean {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return false
        return filename?.trim()?.endsWith(".iso", ignoreCase = true) == true || BlurayIsoImage.isLikelyIsoUrl(url)
    }

    /**
     * Reads [disc]'s clips out of its image through [playbackFactory], BDAV headers stripped.
     * Anything else, such as a subtitle, passes through as it is.
     */
    fun mediaDataFactory(disc: BlurayDisc, playbackFactory: DataSource.Factory): DataSource.Factory =
        BdavM2tsDataSourceFactory(BlurayIsoDataSourceFactory(playbackFactory), disc::isBdavUri)

    /** One timeline over the title's clips. [mediaItem] is the ISO stream's own item. */
    fun create(
        title: BlurayTitle,
        mediaItem: MediaItem,
        dataSourceFactory: DataSource.Factory,
        extractorsFactory: ExtractorsFactory,
        loadErrorHandlingPolicy: LoadErrorHandlingPolicy,
        subtitleParserFactory: SubtitleParser.Factory?,
    ): MediaSource {
        val clipFactory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        subtitleParserFactory?.let(clipFactory::setSubtitleParserFactory)
        val subtitleConfigurations = mediaItem.localConfiguration?.subtitleConfigurations.orEmpty()

        fun clipItem(uri: String, withSubtitles: Boolean): MediaItem =
            MediaItem.Builder()
                .setUri(uri)
                .setMimeType(MimeTypes.VIDEO_MP2T)
                .setMediaId(mediaItem.mediaId)
                .setMediaMetadata(mediaItem.mediaMetadata)
                .setCustomCacheKey(mediaItem.localConfiguration?.customCacheKey)
                .apply { if (withSubtitles) setSubtitleConfigurations(subtitleConfigurations) }
                .build()

        if (title.clipUris.size == 1) {
            return clipFactory.createMediaSource(clipItem(title.clipUris.first(), withSubtitles = true))
        }
        val builder = ConcatenatingMediaSource2.Builder().setMediaItem(mediaItem)
        title.clipUris.forEachIndexed { index, clipUri ->
            // A progressive clip needs a placeholder duration until it is prepared: the playlist's.
            val placeholderMs = title.durationsMs.getOrNull(index)?.takeIf { it > 0 } ?: PLAYLIST_CLIP_PLACEHOLDER_MS
            // Sidecar subtitles have one timeline; with several clips they would restart at each one.
            builder.add(clipFactory.createMediaSource(clipItem(clipUri, withSubtitles = false)), placeholderMs)
        }
        return builder.build()
    }
}
