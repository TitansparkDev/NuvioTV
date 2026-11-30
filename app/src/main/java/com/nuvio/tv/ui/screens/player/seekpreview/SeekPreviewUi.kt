package com.nuvio.tv.ui.screens.player.seekpreview

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.Player
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.ui.screens.player.PlayerRuntimeController
import com.nuvio.tv.ui.screens.player.PlayerUiState
import com.nuvio.tv.ui.screens.player.PlayerViewModel
import com.nuvio.tv.ui.screens.player.formatTime
import com.nuvio.tv.ui.screens.player.bluray.BlurayMediaSources
import com.nuvio.tv.ui.screens.player.isUsingMpvEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

/** How long the preview stays after a seek is committed, as long as the seek-only bar does. */
private const val LINGER_MS = 1_500L

private val FrameWidth = 192.dp
private val FrameHeight = 108.dp
private val FrameShape = RoundedCornerShape(8.dp)
private val Gap = 8.dp

private fun PlayerRuntimeController.seekPreviewTarget(isLive: Boolean): SeekPreviewTarget? {
    // A disc played through its playlist is not the single file behind the stream URL.
    if (currentStreamBluray != null) return null
    if (!isUsingMpvEngine() && BlurayMediaSources.isIsoStream(currentStreamUrl, currentFilename)) return null
    val mediaItem = if (isUsingMpvEngine()) null else exoPlayer?.currentMediaItem?.localConfiguration
    // ExoPlayer may play a redirect target resolved ahead of time instead of the stream URL.
    val url = mediaItem?.uri?.toString() ?: currentStreamUrl
    val eligible = isSeekPreviewEligible(
        url = url,
        mimeType = mediaItem?.mimeType ?: currentStreamMimeType,
        isTorrent = isTorrentStream,
        isLive = isLive,
        hasClearKeys = currentClearKeys != null
    )
    return if (eligible) SeekPreviewTarget(url, currentHeaders) else null
}

private fun PlayerRuntimeController.isMainPlayerBuffering(): Boolean {
    val state = uiState.value
    if (state.isBuffering || state.showLoadingOverlay) return true
    // The buffering state shown after a seek is delayed, so ExoPlayer is asked as well.
    return !isUsingMpvEngine() && exoPlayer?.playbackState == Player.STATE_BUFFERING
}

/**
 * Requests preview frames while the user scrubs or seeks, and owns the controller the seek bar
 * draws from. Everything is released when the player screen goes away.
 */
@Composable
internal fun rememberSeekPreview(viewModel: PlayerViewModel, uiState: PlayerUiState): SeekPreviewController {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val preview = remember(viewModel) {
        SeekPreviewController(context, scope) { viewModel.controller.isMainPlayerBuffering() }
    }

    DisposableEffect(preview) {
        onDispose { preview.close() }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(preview, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) preview.releaseDecoder()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // The main player is about to need decoders: a new stream, a restart or another engine.
    val engine: InternalPlayerEngine = uiState.internalPlayerEngine
    LaunchedEffect(preview, uiState.showLoadingOverlay, uiState.error, uiState.currentStreamUrl, engine) {
        preview.releaseDecoder()
    }

    SeekPreviewDriver(preview, viewModel, uiState)
    return preview
}

/** Its own scope, so the timeline's ticks do not recompose the whole player screen. */
@Composable
private fun SeekPreviewDriver(preview: SeekPreviewController, viewModel: PlayerViewModel, uiState: PlayerUiState) {
    val enabledFlow = remember(viewModel) {
        viewModel.controller.playerSettingsDataStore.playerSettings
            .map { it.seekPreviewEnabled }
            .distinctUntilChanged()
    }
    val enabled by enabledFlow.collectAsState(initial = false)

    val scrubbing = uiState.pendingPreviewSeekPosition != null
    // A tap commits on key release, so the preview outlives the pending position briefly.
    var lingering by remember { mutableStateOf(false) }
    LaunchedEffect(scrubbing) {
        if (scrubbing) {
            lingering = true
        } else if (lingering) {
            delay(LINGER_MS)
            lingering = false
        }
    }

    val active = enabled && (scrubbing || lingering || uiState.showSeekOverlay) &&
        uiState.error == null && !uiState.showLoadingOverlay && !uiState.isLive
    if (!active) {
        LaunchedEffect(preview, enabled) {
            if (enabled) preview.endScrub() else preview.close()
        }
        return
    }
    val timeline by viewModel.playbackTimeline.collectAsState()
    LaunchedEffect(preview, timeline.currentPosition, timeline.duration, uiState.currentStreamUrl) {
        preview.scrubTo(
            newTarget = viewModel.controller.seekPreviewTarget(uiState.isLive),
            positionMs = timeline.currentPosition,
            durationMs = timeline.duration
        )
    }
}

/**
 * The frame and time above the scrub position. It goes directly over the seek bar, takes its
 * width and no height, so nothing below it moves.
 */
@Composable
internal fun SeekPreviewBubble(preview: SeekPreviewController, positionMs: Long, durationMs: Long) {
    if (!preview.isShowing || durationMs <= 0L) return
    val fraction = (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val width = constraints.maxWidth
                val bubble = measurable.measure(Constraints(maxWidth = width))
                layout(width, 0) {
                    val x = (fraction * width - bubble.width / 2f).roundToInt()
                        .coerceIn(0, (width - bubble.width).coerceAtLeast(0))
                    bubble.place(x, -bubble.height - Gap.roundToPx())
                }
            }
    ) {
        preview.frame?.let { frame ->
            Image(
                bitmap = frame,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .size(width = FrameWidth, height = FrameHeight)
                    .clip(FrameShape)
                    .background(Color.Black)
                    .border(1.5.dp, Color.White.copy(alpha = 0.9f), FrameShape)
            )
        }
        Text(
            text = formatTime(positionMs),
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White,
            modifier = Modifier
                .padding(top = 4.dp)
                .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}
