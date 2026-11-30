#!/usr/bin/env bash
#
# Fork-only guard: are the instant playback paths still called from production code?
#
# Several earlier pieces shipped as helpers that nothing called, so their unit tests passed
# while playback behaved as before. Like check-torbox-instant.sh this greps the main source
# tree, so it takes a second and cannot be broken by an unrelated test that stops compiling.
#
# Exit 0 = every call site is wired. Exit 1 = something is missing.
#
#   bash scripts/check-playback-wiring.sh

set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
src="${repo_root}/app/src/main/java/com/nuvio/tv"
problems=()
checked=0

# path-under-src<TAB>marker that must appear inside it
required="\
ui/screens/stream/StreamScreenViewModel.kt	AutoPlayEarlyDecision.
ui/screens/stream/StreamScreenViewModel.kt	searchProgress(
ui/screens/stream/StreamScreenViewModel.kt	PlaybackStartTrace.mark(
ui/screens/player/PlayerRuntimeControllerStreams.kt	AutoPlayEarlyDecision.
ui/screens/home/HomeViewModel.kt	continueWatchingPrefetchTarget(
ui/screens/home/ModernHomeRows.kt	onContinueWatchingFocused
ui/screens/home/ClassicHomeContent.kt	onContinueWatchingFocused
ui/screens/home/GridHomeContent.kt	onContinueWatchingFocused
core/streams/PlaybackPrefetchCoordinator.kt	linkWarmup.warm(
ui/screens/player/PlayerRuntimeControllerErrorRecovery.kt	SourceRecoveryPolicy.
ui/screens/player/PlayerRuntimeControllerMpvEvents.kt	SourceRecoveryPolicy.
ui/screens/player/PlayerRuntimeControllerInitialization.kt	PlaybackStartTrace.mark(
ui/screens/player/PlayerRuntimeControllerPlaybackEvents.kt	PlaybackStartTrace.mark(
core/debrid/TorboxDirectDebridResolver.kt	TorboxTorrentIndex"

while IFS=$'\t' read -r path marker; do
  [[ -z "${path}" ]] && continue
  checked=$((checked + 1))
  file="${src}/${path}"
  if [[ ! -f "${file}" ]]; then
    problems+=("DELETED:   app/src/main/java/com/nuvio/tv/${path}")
  elif ! grep -qF -- "${marker}" "${file}"; then
    problems+=("UNWIRED:   app/src/main/java/com/nuvio/tv/${path} does not contain '${marker}'")
  fi
done <<< "${required}"

if (( ${#problems[@]} > 0 )); then
  {
    echo "Instant playback wiring is incomplete in this tree."
    echo
    for problem in "${problems[@]}"; do
      echo "  ${problem}"
    done
  } >&2
  exit 1
fi

echo "Playback wiring intact: ${checked} markers."
