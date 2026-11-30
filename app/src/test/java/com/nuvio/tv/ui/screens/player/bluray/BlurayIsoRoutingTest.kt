@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player.bluray

import android.app.Application
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SilenceMediaSource
import com.nuvio.tv.ui.screens.player.PlayerMediaSourceFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
// The app's Android Conscrypt shadows the desktop one Robolectric would load.
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [33], application = Application::class)
class BlurayIsoRoutingTest {

    private fun source(url: String, filename: String? = null): MediaSource {
        val context = RuntimeEnvironment.getApplication()
        return PlayerMediaSourceFactory(context).createMediaSource(context, url, emptyMap(), filename = filename)
    }

    @Test fun `only http streams named or pathed iso are disc images`() {
        assertTrue(BlurayMediaSources.isIsoStream("https://host/d/Movie.ISO?token=1", null))
        assertTrue(BlurayMediaSources.isIsoStream("http://host/d/7f3a9", "Movie.BluRay.iso"))
        assertFalse(BlurayMediaSources.isIsoStream("https://host/movie.mkv?name=a.iso", "movie.mkv"))
        assertFalse(BlurayMediaSources.isIsoStream("https://host/movie.iso.mkv", null))
        assertFalse(BlurayMediaSources.isIsoStream("file:///storage/emulated/0/disc.iso", null))
    }

    @Test fun `an iso stream is routed through the disc reader`() {
        assertTrue(source("https://host/d/Movie.iso") is BlurayIsoMediaSource)
        assertTrue(source("https://host/d/7f3a9", filename = "Movie.iso") is BlurayIsoMediaSource)
    }

    @Test fun `other streams take the ordinary media source`() {
        assertTrue(source("https://host/d/movie.mkv") is ProgressiveMediaSource)
        assertTrue(source("https://host/d/live.m3u8") is HlsMediaSource)
    }

    @Test fun `an unreadable image plays as an ordinary stream under its own media item`() {
        val item = MediaItem.Builder().setUri("https://host/d/Movie.iso").build()
        val fallback = SilenceMediaSource(1_000_000L)
        val source = BlurayIsoMediaSource(
            mediaItem = item,
            resolveDisc = { null },
            discSource = { error("there is no disc") },
            fallbackSource = { fallback },
        )
        var timeline: Timeline? = null
        val caller = MediaSource.MediaSourceCaller { _, refreshed -> timeline = refreshed }
        fun published() = timeline!!.getWindow(0, Timeline.Window()).mediaItem

        source.prepareSource(caller, null, PlayerId.UNSET)
        val deadline = System.currentTimeMillis() + 5_000
        while (timeline == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(item, published())

        // A metadata update must not rebuild the source, and the player must see it.
        val renamed = item.buildUpon().setMediaMetadata(MediaMetadata.Builder().setTitle("Movie").build()).build()
        assertTrue(source.canUpdateMediaItem(renamed))
        source.updateMediaItem(renamed)
        assertEquals(renamed, published())
        assertFalse(source.canUpdateMediaItem(MediaItem.fromUri("https://host/d/Other.iso")))

        source.releaseSource(caller)
    }
}
