package com.nuvio.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.diagnostics.PlaybackStartTrace
import com.nuvio.tv.core.diagnostics.StartEntry
import com.nuvio.tv.core.diagnostics.StartPhase
import com.nuvio.tv.core.diagnostics.StartTraceSummary
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.theme.NuvioTheme
import java.util.Locale

@Composable
internal fun InstantPlaybackControls(settings: PlayerSettings, onUpdate: PlaybackSettingsUpdate) {
    SettingsToggleRow(
        title = stringResource(R.string.instant_playback_movie),
        subtitle = stringResource(R.string.instant_playback_note),
        checked = settings.prefetchMovieOnDetails,
        onToggle = { onUpdate { setPrefetchMovieOnDetails(!settings.prefetchMovieOnDetails) } }
    )
    SettingsToggleRow(
        title = stringResource(R.string.instant_playback_episode),
        subtitle = null,
        checked = settings.prefetchEpisodeOnDetails,
        onToggle = { onUpdate { setPrefetchEpisodeOnDetails(!settings.prefetchEpisodeOnDetails) } }
    )
    SettingsToggleRow(
        title = stringResource(R.string.instant_playback_top_source),
        subtitle = null,
        checked = settings.prefetchPrepareTopSource,
        onToggle = { onUpdate { setPrefetchPrepareTopSource(!settings.prefetchPrepareTopSource) } }
    )
    SettingsToggleRow(
        title = stringResource(R.string.instant_playback_fast_start),
        subtitle = stringResource(R.string.instant_playback_fast_start_note),
        checked = settings.autoPlayFastStart,
        onToggle = { onUpdate { setAutoPlayFastStart(!settings.autoPlayFastStart) } }
    )
    SettingsToggleRow(
        title = stringResource(R.string.instant_playback_continue_watching),
        subtitle = stringResource(R.string.instant_playback_continue_watching_note),
        checked = settings.prefetchContinueWatching,
        onToggle = { onUpdate { setPrefetchContinueWatching(!settings.prefetchContinueWatching) } }
    )
    RecentStartTimesRow()
}

@Composable
private fun RecentStartTimesRow() {
    var showDialog by remember { mutableStateOf(false) }
    SettingsActionRow(
        title = stringResource(R.string.startup_trace_title),
        subtitle = null,
        onClick = { showDialog = true }
    )
    if (showDialog) {
        RecentStartTimesDialog(onDismiss = { showDialog = false })
    }
}

@Composable
private fun RecentStartTimesDialog(onDismiss: () -> Unit) {
    val traces = remember { PlaybackStartTrace.recent() }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.startup_trace_title),
        width = 640.dp,
        suppressFirstKeyUp = false
    ) {
        if (traces.isEmpty()) {
            Text(
                text = stringResource(R.string.startup_trace_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = NuvioTheme.colors.TextSecondary
            )
            Button(onClick = onDismiss, modifier = Modifier.focusRequester(focusRequester)) {
                Text(stringResource(R.string.startup_trace_close))
            }
        } else {
            // The rows are focusable so the remote can scroll the list; clicking one closes it.
            LazyColumn(
                modifier = Modifier.heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm),
                contentPadding = PaddingValues(vertical = NuvioTheme.spacing.xs)
            ) {
                itemsIndexed(traces) { index, trace ->
                    StartTraceCard(
                        trace = trace,
                        onClick = onDismiss,
                        modifier = if (index == 0) Modifier.focusRequester(focusRequester) else Modifier
                    )
                }
            }
        }
    }
}

@Composable
private fun StartTraceCard(trace: StartTraceSummary, onClick: () -> Unit, modifier: Modifier) {
    val phases = trace.phases
        .filter { it.deltaMs > 0L }
        .map { stringResource(R.string.startup_trace_phase, stringResource(it.phase.labelRes()), it.deltaMs) }
    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundCard,
            focusedContainerColor = NuvioTheme.colors.FocusBackground
        ),
        scale = CardDefaults.scale(focusedScale = 1f)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Text(
                text = stringResource(
                    R.string.startup_trace_row,
                    stringResource(trace.entry.labelRes()),
                    String.format(Locale.getDefault(), "%.1f", trace.totalMs / 1000.0)
                ),
                style = MaterialTheme.typography.bodyLarge,
                color = NuvioTheme.colors.TextPrimary
            )
            if (phases.isNotEmpty()) {
                Text(
                    text = phases.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = NuvioTheme.colors.TextSecondary
                )
            }
        }
    }
}

private fun StartEntry.labelRes(): Int = when (this) {
    StartEntry.DETAILS -> R.string.startup_trace_entry_details
    StartEntry.CONTINUE_WATCHING -> R.string.startup_trace_entry_continue_watching
    StartEntry.STREAM_PICKER -> R.string.startup_trace_entry_stream_picker
    StartEntry.NEXT_EPISODE -> R.string.startup_trace_entry_next_episode
    StartEntry.OTHER -> R.string.startup_trace_entry_other
}

private fun StartPhase.labelRes(): Int = when (this) {
    StartPhase.PLAY_PRESSED -> R.string.startup_trace_phase_play_pressed
    StartPhase.SEARCH_STARTED -> R.string.startup_trace_phase_search_started
    StartPhase.FIRST_SOURCE_ANSWERED -> R.string.startup_trace_phase_first_source
    StartPhase.AUTOPLAY_DECIDED -> R.string.startup_trace_phase_autoplay_decided
    StartPhase.RESOLVE_STARTED -> R.string.startup_trace_phase_resolve_started
    StartPhase.RESOLVE_FINISHED -> R.string.startup_trace_phase_resolve_finished
    StartPhase.PLAYER_PREPARE -> R.string.startup_trace_phase_player_prepare
    StartPhase.AFR_FINISHED -> R.string.startup_trace_phase_afr_finished
    StartPhase.FIRST_FRAME -> R.string.startup_trace_phase_first_frame
    StartPhase.ERROR -> R.string.startup_trace_phase_error
    StartPhase.RECOVERED -> R.string.startup_trace_phase_recovered
}
