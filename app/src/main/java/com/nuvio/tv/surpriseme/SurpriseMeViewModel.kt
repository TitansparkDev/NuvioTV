package com.nuvio.tv.surpriseme

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.data.local.SurpriseMeSettingsDataStore
import com.nuvio.tv.domain.model.MetaPreview
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class SurpriseStep { KIND, FILTER, ROLLING }

data class SurpriseMeUiState(
    val step: SurpriseStep = SurpriseStep.KIND,
    val moviePosters: List<String> = emptyList(),
    val showPosters: List<String> = emptyList(),
    val kind: SurpriseKind? = null,
    val message: String? = null,
    val navigateTo: MetaPreview? = null,
    /** Whether this profile has a Gemini key, which adds AI picks to the rotation. */
    val geminiEnabled: Boolean = false,
    val geminiKeyMasked: String = "",
    val geminiSaving: Boolean = false,
    val geminiError: String? = null
)

@HiltViewModel
class SurpriseMeViewModel @Inject constructor(
    private val engine: SurpriseMeEngine,
    private val gemini: GeminiRecommender,
    private val settings: SurpriseMeSettingsDataStore
) : ViewModel() {

    private val _state = MutableStateFlow(SurpriseMeUiState())
    val state: StateFlow<SurpriseMeUiState> = _state.asStateFlow()

    private var kind: SurpriseKind = SurpriseKind.SHOW

    init {
        viewModelScope.launch {
            settings.geminiApiKey.collect { key ->
                _state.value = _state.value.copy(
                    geminiEnabled = key.isNotBlank(),
                    geminiKeyMasked = maskKey(key)
                )
            }
        }
        // Fetched per side so one slow addon cannot hold up the other wall of artwork.
        viewModelScope.launch {
            val posters = engine.samplePosters(SurpriseKind.MOVIE)
            _state.value = _state.value.copy(moviePosters = posters)
        }
        viewModelScope.launch {
            val posters = engine.samplePosters(SurpriseKind.SHOW)
            _state.value = _state.value.copy(showPosters = posters)
        }
    }

    fun chooseKind(kind: SurpriseKind) {
        this.kind = kind
        _state.value = _state.value.copy(step = SurpriseStep.FILTER, kind = kind, message = null)
    }

    /** Back from the second question returns to the first instead of leaving. */
    fun back(): Boolean {
        if (_state.value.step != SurpriseStep.FILTER) return false
        _state.value = _state.value.copy(step = SurpriseStep.KIND, message = null)
        return true
    }

    /** Saves (or, when blank, removes) the Gemini key after a quick test request. */
    fun saveGeminiKey(key: String, onDone: () -> Unit) {
        val trimmed = key.trim()
        viewModelScope.launch {
            if (trimmed.isEmpty()) {
                settings.setGeminiApiKey("")
                _state.value = _state.value.copy(geminiError = null)
                onDone()
                return@launch
            }
            _state.value = _state.value.copy(geminiSaving = true, geminiError = null)
            val valid = gemini.validateKey(trimmed)
            if (valid) settings.setGeminiApiKey(trimmed)
            _state.value = _state.value.copy(
                geminiSaving = false,
                geminiError = if (valid) null else GEMINI_INVALID
            )
            if (valid) onDone()
        }
    }

    fun chooseFilter(includeWatched: Boolean) {
        engine.beginSession(kind, includeWatched)
        _state.value = _state.value.copy(step = SurpriseStep.ROLLING, message = null)

        viewModelScope.launch {
            when (val result = engine.roll()) {
                is RollResult.Picked -> _state.value = _state.value.copy(navigateTo = result.item)
                RollResult.NoSources -> backToStart(NO_SOURCES)
                RollResult.NothingLeft -> backToStart(NOTHING_LEFT)
                is RollResult.Failed -> backToStart(result.message)
            }
        }
    }

    fun onNavigationHandled() {
        _state.value = _state.value.copy(navigateTo = null)
    }

    private fun backToStart(message: String) {
        _state.value = _state.value.copy(step = SurpriseStep.KIND, message = message)
    }

    private fun maskKey(key: String): String {
        val trimmed = key.trim()
        return when {
            trimmed.isEmpty() -> ""
            trimmed.length <= 4 -> "••••"
            else -> "••••${trimmed.takeLast(4)}"
        }
    }

    private companion object {
        const val GEMINI_INVALID = "That key did not work. Check it in Google AI Studio and try again."
        const val NO_SOURCES = "Install BingeCat, Simkl or Trakt to use this."
        const val NOTHING_LEFT = "Nothing new left to suggest - try Include watched."
    }
}
