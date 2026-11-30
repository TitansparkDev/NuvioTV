@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player.bluray

import android.os.Handler
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.Util
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.CompositeMediaSource
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.Allocator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Reads the disc in an ISO off the playback thread, then plays its main title. An image that cannot
 * be read plays as an ordinary stream, so its real error, such as a rejected link, reaches the
 * player. The player keeps seeing the stream's own [MediaItem], not the clips inside the image.
 */
internal class BlurayIsoMediaSource(
    mediaItem: MediaItem,
    private val resolveDisc: suspend () -> BlurayDisc?,
    private val discSource: (BlurayDisc) -> MediaSource,
    private val fallbackSource: () -> MediaSource,
) : CompositeMediaSource<Int>() {

    @Volatile
    private var item = mediaItem
    private var resolveJob: Job? = null
    private var child: MediaSource? = null
    private var childTimeline: Timeline? = null

    override fun getMediaItem(): MediaItem = item

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        super.prepareSourceInternal(mediaTransferListener)
        val handler: Handler = Util.createHandlerForCurrentLooper()
        val job = Job()
        resolveJob = job
        CoroutineScope(Dispatchers.IO + job).launch {
            val disc = resolveDisc()
            handler.post {
                // Cancelled when the source was released while the disc was being read.
                if (job.isCancelled) return@post
                val source = disc?.let(discSource) ?: fallbackSource()
                child = source
                prepareChildSource(CHILD_ID, source)
            }
        }
    }

    override fun onChildSourceInfoRefreshed(id: Int, mediaSource: MediaSource, newTimeline: Timeline) {
        childTimeline = newTimeline
        publish(newTimeline)
    }

    private fun publish(timeline: Timeline) {
        refreshSourceInfo(object : ForwardingTimeline(timeline) {
            override fun getWindow(windowIndex: Int, window: Timeline.Window, defaultPositionProjectionUs: Long): Timeline.Window {
                super.getWindow(windowIndex, window, defaultPositionProjectionUs)
                window.mediaItem = item
                return window
            }
        })
    }

    /** Metadata updates keep this source: rebuilding it from the item would lose the disc. */
    override fun canUpdateMediaItem(mediaItem: MediaItem): Boolean =
        mediaItem.localConfiguration == item.localConfiguration

    override fun updateMediaItem(mediaItem: MediaItem) {
        item = mediaItem
        childTimeline?.let(::publish)
    }

    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        checkNotNull(child).createPeriod(id, allocator, startPositionUs)

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        checkNotNull(child).releasePeriod(mediaPeriod)
    }

    override fun releaseSourceInternal() {
        resolveJob?.cancel()
        resolveJob = null
        super.releaseSourceInternal()
        child = null
        childTimeline = null
    }

    private companion object {
        const val CHILD_ID = 0
    }
}
