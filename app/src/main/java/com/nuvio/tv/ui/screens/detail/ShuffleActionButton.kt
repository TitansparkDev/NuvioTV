package com.nuvio.tv.ui.screens.detail

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Shuffle
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.onPreviewKeyEvent
import com.nuvio.tv.ui.util.rememberLongPressKeyTracker
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.tv.material3.Border
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.IconButtonDefaults
import com.nuvio.tv.ui.theme.NuvioTheme

/**
 * The same keys the episode cards and the play button treat as "select". Declared here
 * because the identical predicate in EpisodesSection is private to that file.
 */
private fun isShuffleSelectKey(keyCode: Int): Boolean {
    return keyCode == AndroidKeyEvent.KEYCODE_DPAD_CENTER ||
        keyCode == AndroidKeyEvent.KEYCODE_ENTER ||
        keyCode == AndroidKeyEvent.KEYCODE_NUMPAD_ENTER
}

/**
 * Fork addition. The "play a random episode" control in the hero row.
 *
 * It carries a gradient and a little motion because it is the one button there that does
 * something unpredictable, and it should not read as another utility icon sitting beside
 * "add to library".
 *
 * The motion is deliberately restrained: the gradient drifts slowly, nothing spins. The
 * shuffle glyph is not symmetric, so turning it made the icon look off-centre.
 *
 * The gradient circle and the button (which draws the focus ring) must scale as one. The
 * button's own focus scale is switched off and the shared box takes the same 1.1x the other
 * hero buttons use; scaling both separately left the ring floating outside the circle.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun ShuffleActionButton(
    contentDescription: String,
    onClick: () -> Unit,
    onLongPress: (() -> Unit)? = null,
    onFocused: () -> Unit = {}
) {
    var longPressTriggered by remember { mutableStateOf(false) }
    val longPressKeyTracker = rememberLongPressKeyTracker()
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val transition = rememberInfiniteTransition(label = "shuffleButton")

    // Drifts the gradient across the circle rather than sweeping it around, so there is
    // no seam where the rotation would wrap.
    val gradientShift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2600),
            repeatMode = RepeatMode.Reverse
        ),
        label = "shuffleGradient"
    )

    // Matches IconButtonDefaults' focused scale, which the other hero buttons use.
    val focusScale by animateFloatAsState(
        targetValue = if (isFocused) FOCUSED_SCALE else 1f,
        animationSpec = tween(durationMillis = 160),
        label = "shuffleScale"
    )

    val size = NuvioTheme.spacing.xxxl
    val span = with(androidx.compose.ui.platform.LocalDensity.current) { size.toPx() }
    val gradient = Brush.linearGradient(
        colors = listOf(
            NuvioTheme.colors.Primary,
            NuvioTheme.colors.Secondary,
            NuvioTheme.colors.Primary
        ),
        start = Offset(x = -span + gradientShift * span, y = 0f),
        end = Offset(x = span + gradientShift * span, y = span)
    )

    Box(
        modifier = Modifier
            .scale(focusScale)
            .size(size)
            .background(brush = gradient, shape = CircleShape),
        contentAlignment = Alignment.Center
    ) {
        // The gradient is the Box's background, so the button contributes only its icon,
        // focus ring and ripple - hence the transparent container colours.
        IconButton(
            onClick = {
                if (longPressTriggered) longPressTriggered = false else onClick()
            },
            interactionSource = interactionSource,
            modifier = Modifier
                .size(size)
                .onFocusChanged { state -> if (state.isFocused) onFocused() }
                // Long press picks a random episode but stops at the stream list, matching
                // how a long press on the Play button and on an episode card already work.
                .onPreviewKeyEvent { event ->
                    val native = event.nativeKeyEvent
                    if (onLongPress != null &&
                        longPressKeyTracker.handle(native, ::isShuffleSelectKey) {
                            longPressTriggered = true
                            onLongPress()
                        }
                    ) {
                        if (native.action == AndroidKeyEvent.ACTION_UP) longPressTriggered = false
                        return@onPreviewKeyEvent true
                    }
                    false
                }
                .focusProperties { up = FocusRequester.Cancel },
            colors = IconButtonDefaults.colors(
                containerColor = Color.Transparent,
                focusedContainerColor = Color.Transparent,
                contentColor = Color.White,
                focusedContentColor = Color.White
            ),
            // The same ring as the other hero buttons, drawn on the circle's own edge.
            border = IconButtonDefaults.border(
                focusedBorder = Border(
                    border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs),
                    shape = CircleShape
                )
            ),
            scale = IconButtonDefaults.scale(focusedScale = 1f, pressedScale = 1f),
            shape = IconButtonDefaults.shape(shape = CircleShape)
        ) {
            Icon(
                imageVector = Icons.Default.Shuffle,
                contentDescription = contentDescription,
                modifier = Modifier.size(NuvioTheme.spacing.xl)
            )
        }
    }
}

private const val FOCUSED_SCALE = 1.1f
