package com.nuvio.tv.data.local

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PlayerSettingsAutoPlayWaitTest {
    @get:Rule val folder = TemporaryFolder()

    private val storeJob = Job()
    private val activeIdFlow = MutableStateFlow(1)
    private val stores = HashMap<Int, DataStore<Preferences>>()
    private val settings by lazy {
        PlayerSettingsDataStore(
            factory = mockk {
                every { get(any(), "player_settings") } answers { store(firstArg()) }
            },
            profileManager = mockk<ProfileManager> { every { activeProfileId } returns activeIdFlow },
            context = mockk<Context>(relaxed = true)
        )
    }

    // Reading settings asks the device's locale for the default subtitle language.
    @Before fun fakeDeviceLocale() {
        mockkStatic(Resources::class)
        every { Resources.getSystem() } returns mockk(relaxed = true) {
            every { configuration } returns mockk<Configuration>(relaxed = true)
        }
    }

    @After fun closeStores() {
        unmockkStatic(Resources::class)
        runBlocking { storeJob.cancelAndJoin() }
    }

    @Synchronized
    private fun store(profileId: Int): DataStore<Preferences> = stores.getOrPut(profileId) {
        PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + storeJob)) {
            File(folder.root, "player_settings_$profileId.preferences_pb")
        }
    }

    private suspend fun current() = settings.playerSettings.first()

    @Test fun `a profile without the keys waits for chosen sources, meaning every source`() = runBlocking {
        val loaded = current()

        assertEquals(AutoPlayWaitMode.CHOSEN_SOURCES, loaded.streamAutoPlayWaitMode)
        assertEquals(emptySet<String>(), loaded.streamAutoPlayWaitSources)
    }

    @Test fun `wait mode and sources round-trip under their keys for the active profile only`() = runBlocking {
        settings.setStreamAutoPlayWaitMode(AutoPlayWaitMode.TIMER)
        settings.setStreamAutoPlayWaitSources(setOf("Torrentio", "Jellyfin · Home"))

        val loaded = current()
        assertEquals(AutoPlayWaitMode.TIMER, loaded.streamAutoPlayWaitMode)
        assertEquals(setOf("Torrentio", "Jellyfin · Home"), loaded.streamAutoPlayWaitSources)
        val stored = store(1).data.first()
        assertEquals("TIMER", stored[stringPreferencesKey("stream_auto_play_wait_mode")])
        assertEquals(
            setOf("Torrentio", "Jellyfin · Home"),
            stored[stringSetPreferencesKey("stream_auto_play_wait_sources")]
        )

        activeIdFlow.value = 2
        assertEquals(AutoPlayWaitMode.CHOSEN_SOURCES, current().streamAutoPlayWaitMode)
        assertEquals(emptySet<String>(), current().streamAutoPlayWaitSources)
    }

    @Test fun `an unknown stored wait mode reads as the default`() = runBlocking {
        store(1).edit { it[stringPreferencesKey("stream_auto_play_wait_mode")] = "SOMETHING_ELSE" }

        assertEquals(AutoPlayWaitMode.CHOSEN_SOURCES, current().streamAutoPlayWaitMode)
    }
}
