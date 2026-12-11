// Adapted from NuvioMobile-Enhanced (GPL-3.0), composeApp/src/androidMain/kotlin/com/nuvio/app/features/player/seekpreview/SeekPreviewFrameSource.android.kt
package com.nuvio.tv.ui.screens.player.seekpreview

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.ColorInfo
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.PassthroughShaderProgram
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import com.nuvio.tv.ui.screens.player.PlayerMediaSourceFactory
import com.nuvio.tv.ui.screens.player.PlayerPlaybackNetworking
import kotlinx.coroutines.CompletableDeferred
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val FRAME_WIDTH_PX = 320
private const val FRAME_HEIGHT_PX = FRAME_WIDTH_PX * 9 / 16
private const val GRABBER_MIN_BUFFER_MS = 1_000
private const val GRABBER_MAX_BUFFER_MS = 2_000

/**
 * A 4K remux runs at 60-100 Mbit/s, so two seconds of it is 15-25 MB per scrub step. One
 * keyframe is all a thumbnail needs, and capping the bytes keeps the grabber from competing
 * with the main player for the same debrid connection.
 */
private const val GRABBER_TARGET_BUFFER_BYTES = 12 * 1024 * 1024

/**
 * Software decoders first. On most TV chips the main player already holds the only hardware
 * decoder that can do 4K HEVC or Dolby Vision, and asking for a second one fails outright -
 * which is why previews used to vanish on exactly the files people scrub through most. One
 * keyframe at a time is light work for a software decoder. Media3 still moves decoders that
 * cannot handle the format to the back, and decoder fallback reaches the hardware one if the
 * software decoder will not start.
 */
@OptIn(UnstableApi::class)
private val SoftwareFirstCodecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
    MediaCodecSelector.DEFAULT
        .getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
        .sortedByDescending { it.softwareOnly }
}

/** The file previews are decoded from, as the main player requests it. */
internal data class SeekPreviewTarget(val url: String, val headers: Map<String, String>)

/** Previews are only for http(s) progressive files. */
internal fun isSeekPreviewEligible(
    url: String,
    mimeType: String?,
    isTorrent: Boolean,
    isLive: Boolean,
    hasClearKeys: Boolean
): Boolean {
    if (isTorrent || isLive || hasClearKeys) return false
    if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return false
    if (PlayerMediaSourceFactory.isLoopbackUrl(url)) return false
    val type = mimeType ?: PlayerMediaSourceFactory.inferMimeType(url = url, filename = null)
    return type != MimeTypes.APPLICATION_M3U8 &&
        type != MimeTypes.APPLICATION_MPD &&
        type != MimeTypes.APPLICATION_SS
}

/** Decodes single frames of one file. Main thread only. */
internal interface SeekPreviewFrameSource {
    /** The keyframe near [positionMs]. Throws when the grabber cannot decode the file. */
    suspend fun frameAt(positionMs: Long): Bitmap

    fun release()
}

/**
 * A second, video-only ExoPlayer with a very small buffer. It never plays: each seek decodes one
 * frame, which an effect scales to 320x180 and reads back instead of drawing it anywhere.
 */
internal class ExoSeekPreviewFrameSource(
    private val context: Context,
    private val target: SeekPreviewTarget
) : SeekPreviewFrameSource {
    private var grabber: ExoFrameGrabber? = null

    override suspend fun frameAt(positionMs: Long): Bitmap {
        grabber?.let { return it.seekAndAwait(positionMs) }
        val opened = ExoFrameGrabber(context, target)
        grabber = opened
        return opened.openAndAwait(positionMs)
    }

    override fun release() {
        grabber?.release()
        grabber = null
    }
}

@OptIn(UnstableApi::class)
private class ExoFrameGrabber(context: Context, private val target: SeekPreviewTarget) {
    private val pending = AtomicReference<CompletableDeferred<Bitmap>?>(null)
    private val frameNeedsRendering = AtomicBoolean(false)

    @Volatile
    private var lastFrame: Bitmap? = null
    private val player: ExoPlayer

    init {
        val mediaSourceFactory = DefaultMediaSourceFactory(
            PlayerPlaybackNetworking.createHttpDataSourceFactory(target.headers),
            DefaultExtractorsFactory()
        )
        val renderersFactory = RenderersFactory { handler, videoListener, _, _, _ ->
            arrayOf<Renderer>(GrabberVideoRenderer(context, handler, videoListener))
        }
        player = ExoPlayer.Builder(context, renderersFactory, mediaSourceFactory)
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(GRABBER_MIN_BUFFER_MS, GRABBER_MAX_BUFFER_MS, 0, 0)
                    .setTargetBufferBytes(GRABBER_TARGET_BUFFER_BYTES)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build()
            )
            .setSeekParameters(SeekParameters.CLOSEST_SYNC)
            .build()
    }

    suspend fun openAndAwait(positionMs: Long): Bitmap = await {
        player.addListener(Listener())
        player.setVideoEffects(
            listOf(
                Presentation.createForWidthAndHeight(
                    FRAME_WIDTH_PX,
                    FRAME_HEIGHT_PX,
                    Presentation.LAYOUT_SCALE_TO_FIT
                ),
                // glReadPixels returns the bottom row first.
                MatrixTransformation { Matrix().apply { setScale(1f, -1f) } },
                FrameReader()
            )
        )
        player.setMediaItem(MediaItem.fromUri(target.url), positionMs)
        player.playWhenReady = false
        player.prepare()
    }

    suspend fun seekAndAwait(positionMs: Long): Bitmap {
        player.playerError?.let { throw it }
        return await {
            frameNeedsRendering.set(false)
            player.seekTo(positionMs)
        }
    }

    private suspend fun await(start: () -> Unit): Bitmap {
        val request = CompletableDeferred<Bitmap>()
        check(pending.compareAndSet(null, request)) { "a frame request is already running" }
        return try {
            start()
            request.await()
        } finally {
            pending.compareAndSet(request, null)
        }
    }

    fun release() {
        pending.getAndSet(null)?.cancel()
        player.release()
    }

    private fun deliver(bitmap: Bitmap) {
        lastFrame = bitmap
        pending.getAndSet(null)?.complete(bitmap)
    }

    private inner class Listener : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            pending.getAndSet(null)?.completeExceptionally(error)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            // A seek that does not reset the renderer produces no new frame.
            if (playbackState == Player.STATE_READY && !frameNeedsRendering.get()) {
                val repeat = lastFrame ?: return
                pending.getAndSet(null)?.complete(repeat)
            }
        }
    }

    private inner class FrameReader : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
            FrameReadingShaderProgram()
    }

    private inner class FrameReadingShaderProgram : PassthroughShaderProgram() {
        private var buffer: ByteBuffer = ByteBuffer.allocateDirect(0)

        override fun queueInputFrame(
            glObjectsProvider: GlObjectsProvider,
            inputTexture: GlTextureInfo,
            presentationTimeUs: Long
        ) {
            val width = inputTexture.width
            val height = inputTexture.height
            val size = width * height * 4
            if (buffer.capacity() != size) buffer = ByteBuffer.allocateDirect(size)
            buffer.clear()
            try {
                GlUtil.focusFramebufferUsingCurrentContext(inputTexture.fboId, width, height)
                GlUtil.checkGlError()
                GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
                GlUtil.checkGlError()
            } catch (error: GlUtil.GlException) {
                onError(error)
                return
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)
            deliver(bitmap)
            inputListener.onInputFrameProcessed(inputTexture)
        }
    }

    /** Renders exactly one frame after each seek. */
    private inner class GrabberVideoRenderer(
        context: Context,
        eventHandler: android.os.Handler,
        eventListener: VideoRendererEventListener
    ) : MediaCodecVideoRenderer(
        MediaCodecVideoRenderer.Builder(context)
            .setMediaCodecSelector(SoftwareFirstCodecSelector)
            .setEnableDecoderFallback(true)
            .setAllowedJoiningTimeMs(0)
            .setEventHandler(eventHandler)
            .setEventListener(eventListener)
            .setMaxDroppedFramesToNotify(0)
    ) {
        private var frameRenderedSinceReset = false
        private var effectsFromPlayer: List<Effect> = emptyList()
        private var rotation: Effect? = null

        override fun onStreamChanged(
            formats: Array<Format>,
            startPositionUs: Long,
            offsetUs: Long,
            mediaPeriodId: MediaSource.MediaPeriodId
        ) {
            super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
            frameRenderedSinceReset = false
            setRotation(null)
        }

        override fun setVideoEffects(effects: List<Effect>) {
            effectsFromPlayer = effects
            applyEffects()
        }

        override fun maybeInitializeProcessingPipeline(format: Format): Boolean {
            // HDR input is treated as SDR: washed out is fine for a thumbnail, failing is not.
            val sdrFormat = if (ColorInfo.isTransferHdr(format.colorInfo)) {
                format.buildUpon().setColorInfo(ColorInfo.SDR_BT709_LIMITED).build()
            } else {
                format
            }
            return super.maybeInitializeProcessingPipeline(sdrFormat)
        }

        override fun onInputFormatChanged(formatHolder: FormatHolder): DecoderReuseEvaluation? {
            val format = formatHolder.format
            if (format != null && format.rotationDegrees != 0) {
                setRotation(
                    ScaleAndRotateTransformation.Builder()
                        .setRotationDegrees((360 - format.rotationDegrees).toFloat())
                        .build()
                )
                formatHolder.format = format.buildUpon().setRotationDegrees(0).build()
            }
            return super.onInputFormatChanged(formatHolder)
        }

        override fun isReady(): Boolean = frameRenderedSinceReset

        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            if (!frameRenderedSinceReset) super.render(positionUs, elapsedRealtimeUs)
        }

        override fun processOutputBuffer(
            positionUs: Long,
            elapsedRealtimeUs: Long,
            codec: MediaCodecAdapter?,
            buffer: ByteBuffer?,
            bufferIndex: Int,
            bufferFlags: Int,
            sampleCount: Int,
            bufferPresentationTimeUs: Long,
            isDecodeOnlyBuffer: Boolean,
            isLastBuffer: Boolean,
            format: Format
        ): Boolean {
            if (frameRenderedSinceReset) return false
            return super.processOutputBuffer(
                positionUs,
                elapsedRealtimeUs,
                codec,
                buffer,
                bufferIndex,
                bufferFlags,
                sampleCount,
                bufferPresentationTimeUs,
                isDecodeOnlyBuffer,
                isLastBuffer,
                format
            )
        }

        override fun renderOutputBufferV21(
            codec: MediaCodecAdapter,
            index: Int,
            presentationTimeUs: Long,
            releaseTimeNs: Long
        ) {
            if (frameRenderedSinceReset) return
            frameRenderedSinceReset = true
            super.renderOutputBufferV21(codec, index, presentationTimeUs, releaseTimeNs)
        }

        override fun onPositionReset(positionUs: Long, joining: Boolean) {
            frameRenderedSinceReset = false
            frameNeedsRendering.set(true)
            super.onPositionReset(positionUs, joining)
        }

        private fun setRotation(value: Effect?) {
            rotation = value
            applyEffects()
        }

        private fun applyEffects() {
            super.setVideoEffects(listOfNotNull(rotation) + effectsFromPlayer)
        }
    }
}
