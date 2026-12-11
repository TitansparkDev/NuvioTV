package com.nuvio.tv.surpriseme

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Casino
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.NewReleases
import androidx.compose.material.icons.filled.Tv
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.R
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.delay

/**
 * Fork addition. The "Surprise me" picker.
 *
 * Two full-height choices per step rather than a list: on a remote, a left/right pair is
 * one press and no reading. The first step is backed by real poster art pulled from the
 * owner's own catalogues, slowly drifting so the screen feels alive without pulling focus.
 *
 * Steps slide in the direction you are travelling (forward to the right, Back to the
 * left), and rolling shows a poster reel instead of a bare line of text.
 *
 * The result is deliberately NOT shown here. Rolling sends the owner to the title's own
 * detail page, where everything already works - episodes, cast, play - and "Roll again"
 * plus "Done" buttons appear in the hero for as long as they are on a rolled title.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun SurpriseMeScreen(
    onOpenTitle: (itemId: String, itemType: String) -> Unit,
    onBack: () -> Unit,
    viewModel: SurpriseMeViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showGeminiDialog by remember { mutableStateOf(false) }

    BackHandler(enabled = state.step == SurpriseStep.FILTER) { viewModel.back() }

    LaunchedEffect(state.navigateTo) {
        state.navigateTo?.let { pick ->
            viewModel.onNavigationHandled()
            onOpenTitle(pick.id, pick.rawType)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(NuvioTheme.colors.Background)
    ) {
        AmbientGlow()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(NuvioTheme.spacing.xxl),
            verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg)
        ) {
            Header(step = state.step)

            AnimatedVisibility(
                visible = state.message != null,
                enter = fadeIn() + slideInVertically { -it / 2 },
                exit = fadeOut()
            ) {
                Text(
                    text = state.message.orEmpty(),
                    style = MaterialTheme.typography.bodyLarge,
                    color = NuvioTheme.extendedColors.textSecondary
                )
            }

            AnimatedContent(
                targetState = state.step,
                transitionSpec = { stepTransition(initialState, targetState) },
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                label = "surpriseStep"
            ) { step ->
                when (step) {
                    SurpriseStep.KIND -> KindStep(
                        moviePosters = state.moviePosters,
                        showPosters = state.showPosters,
                        onChoose = viewModel::chooseKind
                    )
                    SurpriseStep.FILTER -> FilterStep(onChoose = viewModel::chooseFilter)
                    SurpriseStep.ROLLING -> RollingStep(
                        posters = when (state.kind) {
                            SurpriseKind.MOVIE -> state.moviePosters
                            else -> state.showPosters
                        }.ifEmpty { state.moviePosters + state.showPosters }
                    )
                }
            }

            AnimatedVisibility(
                visible = state.step == SurpriseStep.KIND,
                enter = fadeIn(tween(400, delayMillis = 250)),
                exit = fadeOut(tween(150))
            ) {
                GeminiChip(
                    enabled = state.geminiEnabled,
                    masked = state.geminiKeyMasked,
                    onClick = { showGeminiDialog = true }
                )
            }
        }
    }

    if (showGeminiDialog) {
        GeminiKeyDialog(
            saving = state.geminiSaving,
            error = state.geminiError,
            hasKey = state.geminiEnabled,
            onSave = { key -> viewModel.saveGeminiKey(key) { showGeminiDialog = false } },
            onClear = { viewModel.saveGeminiKey("") { showGeminiDialog = false } },
            onDismiss = { showGeminiDialog = false }
        )
    }
}

private fun stepTransition(from: SurpriseStep, to: SurpriseStep): ContentTransform {
    val forward = to.ordinal > from.ordinal
    val direction = if (forward) 1 else -1
    val enter = slideInHorizontally(tween(420, easing = FastOutSlowInEasing)) { direction * it / 4 } +
        fadeIn(tween(320, delayMillis = 60))
    val exit = slideOutHorizontally(tween(320, easing = FastOutSlowInEasing)) { -direction * it / 4 } +
        fadeOut(tween(220))
    return enter togetherWith exit
}

/** Two soft colour pools that wander behind everything, so the screen never sits flat. */
@Composable
private fun BoxScope.AmbientGlow() {
    val transition = rememberInfiniteTransition(label = "glow")
    val drift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(14_000, easing = LinearEasing), RepeatMode.Reverse),
        label = "glowDrift"
    )
    val primary = NuvioTheme.colors.Primary
    val secondary = NuvioTheme.colors.Secondary
    Box(
        modifier = Modifier
            .matchParentSize()
            .graphicsLayer { alpha = 0.55f }
            .background(
                Brush.radialGradient(
                    colors = listOf(primary.copy(alpha = 0.22f), Color.Transparent),
                    center = androidx.compose.ui.geometry.Offset(300f + 900f * drift, 120f),
                    radius = 900f
                )
            )
            .background(
                Brush.radialGradient(
                    colors = listOf(secondary.copy(alpha = 0.18f), Color.Transparent),
                    center = androidx.compose.ui.geometry.Offset(1600f - 900f * drift, 900f),
                    radius = 1000f
                )
            )
    )
}

@Composable
private fun Header(step: SurpriseStep) {
    val transition = rememberInfiniteTransition(label = "header")
    val spin by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "headerSpin"
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(listOf(NuvioTheme.colors.Secondary, NuvioTheme.colors.Primary))
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Casino,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier
                    .size(26.dp)
                    .rotate(if (step == SurpriseStep.ROLLING) spin else 0f)
            )
        }

        AnimatedContent(
            targetState = step,
            transitionSpec = {
                (fadeIn(tween(300)) + slideInVertically(tween(300)) { it / 2 }) togetherWith
                    (fadeOut(tween(200)) + slideOutVertically(tween(200)) { -it / 2 })
            },
            modifier = Modifier.weight(1f),
            label = "headerTitle"
        ) { current ->
            Text(
                text = stringResource(
                    when (current) {
                        SurpriseStep.KIND -> R.string.surprise_me_step_kind
                        SurpriseStep.FILTER -> R.string.surprise_me_step_filter
                        SurpriseStep.ROLLING -> R.string.surprise_me_thinking
                    }
                ),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = NuvioTheme.colors.TextPrimary
            )
        }

        StepDots(current = step)
    }
}

@Composable
private fun StepDots(current: SurpriseStep) {
    Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
        SurpriseStep.entries.forEach { step ->
            val active = step == current
            val width by animateFloatAsState(
                targetValue = if (active) 28f else 10f,
                animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy),
                label = "dotWidth"
            )
            Box(
                modifier = Modifier
                    .height(10.dp)
                    .width(width.dp)
                    .clip(CircleShape)
                    .background(
                        if (step.ordinal <= current.ordinal) NuvioTheme.colors.Primary
                        else NuvioTheme.colors.TextPrimary.copy(alpha = 0.2f)
                    )
            )
        }
    }
}

@Composable
private fun KindStep(
    moviePosters: List<String>,
    showPosters: List<String>,
    onChoose: (SurpriseKind) -> Unit
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg)
    ) {
        ChoiceTile(
            title = stringResource(R.string.surprise_me_movies),
            subtitle = stringResource(R.string.surprise_me_movies_hint),
            icon = Icons.Default.Movie,
            posters = moviePosters,
            tint = NuvioTheme.colors.Primary,
            entranceDelayMs = 0,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .focusRequester(firstFocus),
            onClick = { onChoose(SurpriseKind.MOVIE) }
        )
        ChoiceTile(
            title = stringResource(R.string.surprise_me_shows),
            subtitle = stringResource(R.string.surprise_me_shows_hint),
            icon = Icons.Default.Tv,
            posters = showPosters,
            tint = NuvioTheme.colors.Secondary,
            entranceDelayMs = 90,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            onClick = { onChoose(SurpriseKind.SHOW) }
        )
    }
}

@Composable
private fun FilterStep(onChoose: (includeWatched: Boolean) -> Unit) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg)
    ) {
        // No artwork here on purpose: this step is a rule, not a mood, and covering it
        // in posters would say nothing true about either option.
        ChoiceTile(
            title = stringResource(R.string.surprise_me_only_new),
            subtitle = stringResource(R.string.surprise_me_only_new_hint),
            icon = Icons.Default.NewReleases,
            posters = emptyList(),
            tint = NuvioTheme.colors.Primary,
            entranceDelayMs = 0,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .focusRequester(firstFocus),
            onClick = { onChoose(false) }
        )
        ChoiceTile(
            title = stringResource(R.string.surprise_me_include_watched),
            subtitle = stringResource(R.string.surprise_me_include_watched_hint),
            icon = Icons.Default.History,
            posters = emptyList(),
            tint = NuvioTheme.colors.Secondary,
            entranceDelayMs = 90,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            onClick = { onChoose(true) }
        )
    }
}

/**
 * The wait between choosing and landing on a title. A poster reel spins through the
 * owner's own artwork, slowing as it goes, so even a slow catalogue feels like a roll.
 */
@Composable
private fun RollingStep(posters: List<String>) {
    var index by remember { mutableIntStateOf(0) }
    LaunchedEffect(posters) {
        if (posters.size < 2) return@LaunchedEffect
        var interval = 90L
        while (true) {
            delay(interval)
            index = (index + 1) % posters.size
            interval = (interval * 1.08).toLong().coerceAtMost(420L)
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight(0.78f)
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(NuvioTheme.radii.xl))
                .background(NuvioTheme.colors.BackgroundCard)
                .border(
                    BorderStroke(
                        2.dp,
                        Brush.linearGradient(listOf(NuvioTheme.colors.Secondary, NuvioTheme.colors.Primary))
                    ),
                    RoundedCornerShape(NuvioTheme.radii.xl)
                ),
            contentAlignment = Alignment.Center
        ) {
            if (posters.isEmpty()) {
                Icon(
                    imageVector = Icons.Default.Casino,
                    contentDescription = null,
                    tint = NuvioTheme.colors.Primary,
                    modifier = Modifier.size(72.dp)
                )
            } else {
                AnimatedContent(
                    targetState = index,
                    transitionSpec = {
                        (slideInVertically(tween(160)) { it } + fadeIn(tween(160))) togetherWith
                            (slideOutVertically(tween(160)) { -it } + fadeOut(tween(160)))
                    },
                    label = "reel"
                ) { i ->
                    AsyncImage(
                        model = posters[i % posters.size],
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
        Spacer(Modifier.height(NuvioTheme.spacing.lg))
        Text(
            text = stringResource(R.string.surprise_me_rolling_hint),
            style = MaterialTheme.typography.titleMedium,
            color = NuvioTheme.extendedColors.textSecondary
        )
    }
}

/**
 * One full-height choice. The poster wall behind it is a real grid of artwork under a
 * heavy scrim, so the label always stays legible no matter what art comes back. The wall
 * drifts slowly (a Ken Burns pan) and the tile springs forward when focused.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ChoiceTile(
    title: String,
    subtitle: String,
    icon: ImageVector,
    posters: List<String>,
    tint: Color,
    entranceDelayMs: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isFocused) 1.03f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMediumLow),
        label = "tileScale"
    )
    val glow by animateFloatAsState(
        targetValue = if (isFocused) 1f else 0f,
        animationSpec = tween(220),
        label = "tileGlow"
    )
    val shape = RoundedCornerShape(NuvioTheme.radii.xl)

    // Staggered entrance: each tile rises in shortly after the previous one.
    val entrance = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(entranceDelayMs.toLong())
        entrance.animateTo(1f, tween(420, easing = FastOutSlowInEasing))
    }

    val transition = rememberInfiniteTransition(label = "kenBurns")
    val pan by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(18_000, easing = LinearEasing), RepeatMode.Reverse),
        label = "pan"
    )

    Card(
        onClick = onClick,
        interactionSource = interactionSource,
        modifier = modifier.graphicsLayer {
            scaleX = scale
            scaleY = scale
            alpha = entrance.value
            translationY = (1f - entrance.value) * 60f
        },
        shape = CardDefaults.shape(shape = shape),
        colors = CardDefaults.colors(containerColor = NuvioTheme.colors.BackgroundCard),
        border = CardDefaults.border(
            focusedBorder = Border(border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs), shape = shape)
        ),
        scale = CardDefaults.scale(focusedScale = 1f)
    ) {
        Box(modifier = Modifier.fillMaxSize().clip(shape)) {
            androidx.compose.animation.AnimatedVisibility(
                visible = posters.isNotEmpty(),
                enter = fadeIn(tween(700)),
                exit = fadeOut()
            ) {
                PosterWall(
                    posters = posters,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val zoom = 1.12f + 0.06f * pan
                            scaleX = zoom
                            scaleY = zoom
                            translationY = -60f + 120f * pan
                        }
                )
            }

            // Scrim: darkens the art and leans it towards this tile's accent, which is
            // what keeps two walls of arbitrary posters looking like one designed screen.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.55f),
                                tint.copy(alpha = 0.3f + 0.25f * glow),
                                Color.Black.copy(alpha = 0.88f)
                            )
                        )
                    )
            )

            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(NuvioTheme.spacing.lg),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .graphicsLayer {
                            val pop = 1f + 0.12f * glow
                            scaleX = pop
                            scaleY = pop
                        }
                        .clip(CircleShape)
                        .background(tint.copy(alpha = 0.35f + 0.4f * glow)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(32.dp)
                    )
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/** A plain 3-wide poster grid. Not lazy: it never scrolls and holds at most a dozen. */
@Composable
private fun PosterWall(posters: List<String>, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        posters.chunked(3).forEach { row ->
            Row(modifier = Modifier.fillMaxWidth()) {
                row.forEach { poster ->
                    AsyncImage(
                        model = poster,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .weight(1f)
                            .aspectRatio(2f / 3f)
                            .padding(1.dp)
                    )
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun GeminiChip(enabled: Boolean, masked: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard,
            contentColor = NuvioTheme.colors.TextPrimary,
            focusedContainerColor = NuvioTheme.colors.Primary,
            focusedContentColor = Color.White
        ),
        shape = ButtonDefaults.shape(shape = CircleShape)
    ) {
        Icon(
            imageVector = Icons.Default.AutoAwesome,
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(NuvioTheme.spacing.sm))
        Text(
            text = if (enabled) stringResource(R.string.surprise_me_ai_on, masked)
            else stringResource(R.string.surprise_me_ai_off),
            style = MaterialTheme.typography.titleSmall
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun GeminiKeyDialog(
    saving: Boolean,
    error: String?,
    hasKey: Boolean,
    onSave: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    var value by remember { mutableStateOf("") }
    var isInputFocused by remember { mutableStateOf(false) }
    val inputFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val fieldShape = RoundedCornerShape(10.dp)

    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.surprise_me_ai_dialog_title),
        subtitle = stringResource(R.string.surprise_me_ai_dialog_subtitle),
        width = 700.dp
    ) {
        Card(
            onClick = { inputFocusRequester.requestFocus() },
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { isInputFocused = it.isFocused || it.hasFocus },
            colors = CardDefaults.colors(
                containerColor = NuvioTheme.colors.BackgroundElevated,
                focusedContainerColor = NuvioTheme.colors.BackgroundElevated
            ),
            border = CardDefaults.border(
                border = Border(BorderStroke(NuvioTheme.spacing.hairline, NuvioTheme.colors.Border), shape = fieldShape),
                focusedBorder = Border(NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs), shape = fieldShape)
            ),
            shape = CardDefaults.shape(fieldShape),
            scale = CardDefaults.scale(focusedScale = 1f)
        ) {
            Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = NuvioTheme.spacing.md)) {
                BasicTextField(
                    value = value,
                    onValueChange = { value = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(inputFocusRequester)
                        .onKeyEvent { event ->
                            event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_CENTER &&
                                event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN
                        },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(onDone = { keyboardController?.hide() }),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = NuvioTheme.colors.TextPrimary),
                    cursorBrush = SolidColor(if (isInputFocused) NuvioTheme.colors.Primary else Color.Transparent),
                    decorationBox = { innerTextField ->
                        if (value.isEmpty()) {
                            Text(
                                text = stringResource(R.string.surprise_me_ai_dialog_placeholder),
                                style = MaterialTheme.typography.bodyMedium,
                                color = NuvioTheme.colors.TextTertiary
                            )
                        }
                        innerTextField()
                    }
                )
            }
        }

        androidx.compose.animation.AnimatedVisibility(visible = error != null, enter = fadeIn() + scaleIn(initialScale = 0.95f), exit = fadeOut() + scaleOut()) {
            Text(
                text = error.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.Error
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.colors(
                    containerColor = NuvioTheme.colors.BackgroundElevated,
                    contentColor = NuvioTheme.colors.TextPrimary
                )
            ) { Text(stringResource(R.string.action_cancel)) }
            if (hasKey) {
                Spacer(modifier = Modifier.width(NuvioTheme.spacing.sm))
                Button(
                    onClick = onClear,
                    colors = ButtonDefaults.colors(
                        containerColor = NuvioTheme.colors.BackgroundElevated,
                        contentColor = NuvioTheme.colors.TextPrimary
                    )
                ) { Text(stringResource(R.string.action_clear)) }
            }
            Spacer(modifier = Modifier.width(NuvioTheme.spacing.sm))
            Button(
                onClick = { if (!saving && value.isNotBlank()) onSave(value) },
                colors = ButtonDefaults.colors(
                    containerColor = NuvioTheme.colors.BackgroundCard,
                    contentColor = NuvioTheme.colors.TextPrimary
                )
            ) {
                Text(if (saving) stringResource(R.string.action_saving) else stringResource(R.string.action_save))
            }
        }
    }
}
