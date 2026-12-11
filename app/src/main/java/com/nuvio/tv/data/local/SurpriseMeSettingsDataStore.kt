package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Fork addition. Per-profile settings for Surprise me.
 *
 * Only the optional Gemini key lives here. It is per profile because the picks it makes
 * are built from that profile's own watch history and library.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class SurpriseMeSettingsDataStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    private companion object {
        const val FEATURE = "surprise_me_settings"
    }

    private val geminiKeyKey = stringPreferencesKey("gemini_api_key")

    val geminiApiKey: Flow<String> = profileManager.activeProfileId.flatMapLatest { pid ->
        factory.get(pid, FEATURE).data.map { it[geminiKeyKey].orEmpty() }
    }

    suspend fun setGeminiApiKey(key: String) {
        factory.get(profileManager.activeProfileId.value, FEATURE).edit { prefs ->
            val trimmed = key.trim()
            if (trimmed.isEmpty()) prefs.remove(geminiKeyKey) else prefs[geminiKeyKey] = trimmed
        }
    }
}
