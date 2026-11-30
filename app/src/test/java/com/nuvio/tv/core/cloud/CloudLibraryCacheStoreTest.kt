package com.nuvio.tv.core.cloud

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.nuvio.tv.core.debrid.DebridProviders
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.data.remote.api.PremiumizeApi
import com.nuvio.tv.data.remote.dto.PremiumizeCloudFileDto
import com.nuvio.tv.data.remote.dto.PremiumizeItemListAllDto
import com.nuvio.tv.domain.model.DebridSettings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import retrofit2.Response

class CloudLibraryCacheStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private var now = 1_000_000_000_000L
    private val jobs = mutableListOf<Job>()
    private val file: File by lazy { File(folder.root, "cloud_library_cache.preferences_pb") }
    private val provider = DebridProviders.Premiumize

    @After
    fun tearDown() = runBlocking {
        jobs.forEach { it.cancelAndJoin() }
    }

    /** A store as a new app process would see it: empty memory over the same file. */
    private suspend fun newStore(): CloudLibraryCacheStore {
        jobs.forEach { it.cancelAndJoin() }
        val job = Job().also(jobs::add)
        val dataStore = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }
        return CloudLibraryCacheStore(dataStore) { now }
    }

    @Test
    fun `cached list is returned before the refresh completes and success replaces it`() = runBlocking<Unit> {
        newStore().save(1, provider, KEY, listOf(item("old")))
        val response = CompletableDeferred<Response<PremiumizeItemListAllDto>>()
        val store = newStore()
        val repository = repository(store) { response.await() }
        val shown = CompletableDeferred<CloudLibraryUiState>()

        val refresh = async { repository.refresh(onCached = { shown.complete(it) }) }
        val cached = withTimeout(10_000) { shown.await() }

        assertFalse(refresh.isCompleted)
        assertTrue(cached.isLoaded)
        assertTrue(cached.isRefreshing)
        assertEquals(listOf("old"), cached.items.map { it.name })

        response.complete(listing("new.mkv"))
        val refreshed = refresh.await()

        assertFalse(refreshed.isRefreshing)
        assertEquals(listOf("new.mkv"), refreshed.items.map { it.name })
        assertEquals(listOf("new.mkv"), newStore().load(1, provider, KEY)?.map { it.name })
    }

    @Test
    fun `failed refresh keeps the cached list`() = runBlocking<Unit> {
        val store = newStore()
        store.save(1, provider, KEY, listOf(item("old")))

        val failed = repository(store) { throw IOException("offline") }.refresh()

        assertEquals(listOf("old"), failed.items.map { it.name })
        assertEquals("offline", failed.providers.single().errorMessage)
        assertEquals(listOf("old"), newStore().load(1, provider, KEY)?.map { it.name })
    }

    @Test
    fun `a cancelled refresh never returns the cached list`() = runBlocking<Unit> {
        val store = newStore()
        store.save(1, provider, KEY, listOf(item("old")))
        val requested = CompletableDeferred<Unit>()
        val repository = repository(store) {
            requested.complete(Unit)
            awaitCancellation()
        }
        var returned: CloudLibraryUiState? = null
        val refresh = launch { returned = repository.refresh() }
        withTimeout(10_000) { requested.await() }

        refresh.cancelAndJoin()

        assertNull(returned)
    }

    @Test
    fun `nothing is shown early when there is no cached list`() = runBlocking<Unit> {
        val shown = mutableListOf<CloudLibraryUiState>()

        repository(newStore()) { listing("new.mkv") }.refresh(onCached = shown::add)

        assertTrue(shown.isEmpty())
    }

    @Test
    fun `another account or profile never sees the list`() = runBlocking<Unit> {
        val store = newStore()
        store.save(1, provider, KEY, listOf(item("mine")))
        val shown = mutableListOf<CloudLibraryUiState>()

        val other = repository(store, apiKey = "other-key") { throw IOException("offline") }
            .refresh(onCached = shown::add)

        assertTrue(shown.isEmpty())
        assertTrue(other.items.isEmpty())
        assertOnlyOwnerCanRead(store)
        // Opening a second store closes the first, so this one is checked last.
        assertOnlyOwnerCanRead(newStore())
    }

    private suspend fun assertOnlyOwnerCanRead(store: CloudLibraryCacheStore) {
        assertNull(store.load(1, provider, "other-key"))
        assertNull(store.load(2, provider, KEY))
        assertNull(store.load(1, DebridProviders.Torbox, KEY))
        assertEquals(listOf("mine"), store.load(1, provider, KEY)?.map { it.name })
    }

    @Test
    fun `entries older than seven days are dropped from memory and disk`() = runBlocking<Unit> {
        val store = newStore()
        store.save(1, provider, KEY, listOf(item("old")))

        now += SEVEN_DAYS_MS
        assertEquals(1, store.load(1, provider, KEY)?.size)

        now += 1
        assertNull(store.load(1, provider, KEY))
        assertNull(newStore().load(1, provider, KEY))

        now -= SEVEN_DAYS_MS
        assertNull("The expired entry must be gone from disk", newStore().load(1, provider, KEY))
    }

    @Test
    fun `saving removes other expired entries`() = runBlocking<Unit> {
        newStore().save(1, provider, KEY, listOf(item("old")))
        val savedAt = now

        now += SEVEN_DAYS_MS + 1
        newStore().save(2, provider, KEY, listOf(item("current")))

        now = savedAt
        assertNull(newStore().load(1, provider, KEY))
    }

    @Test
    fun `disk copy keeps what playback needs and no URL or key`() = runBlocking<Unit> {
        val saved = CloudLibraryItem(
            providerId = provider.id,
            providerName = provider.displayName,
            id = "folder:Show",
            type = CloudLibraryItemType.File,
            name = "https://host.example/dl/Show?token=secret-token",
            status = "Ready",
            sizeBytes = 30L,
            files = listOf(
                CloudLibraryFile(
                    id = "f1",
                    name = "Episode 1.mkv",
                    sizeBytes = 10L,
                    mimeType = "video/x-matroska",
                    playbackUrl = "https://cdn.example/secret-link"
                ),
                CloudLibraryFile(id = null, name = "notes.txt", playable = false)
            )
        )
        newStore().save(1, provider, KEY, listOf(saved))

        val restored = newStore().load(1, provider, KEY)

        assertEquals(
            listOf(
                saved.copy(
                    name = "Show",
                    status = null,
                    files = listOf(
                        CloudLibraryFile(id = "f1", name = "Episode 1.mkv", sizeBytes = 10L),
                        CloudLibraryFile(id = null, name = "notes.txt", playable = false)
                    )
                )
            ),
            restored
        )
        val written = file.readBytes().toString(Charsets.ISO_8859_1)
        assertTrue(written.contains("Episode 1.mkv"))
        listOf("://", "secret", KEY).forEach { forbidden ->
            assertFalse("File must not contain $forbidden", written.contains(forbidden))
        }
    }

    private fun repository(
        store: CloudLibraryCacheStore,
        apiKey: String = KEY,
        list: suspend () -> Response<PremiumizeItemListAllDto>
    ): CloudLibraryRepository {
        val premiumize = mockk<PremiumizeApi> { coEvery { listAllItems(any()) } coAnswers { list() } }
        return CloudLibraryRepository(
            context = mockk(relaxed = true),
            dataStore = mockk<DebridSettingsDataStore> {
                every { settings } returns MutableStateFlow(DebridSettings(premiumizeApiKey = apiKey))
            },
            profileManager = mockk<ProfileManager> { every { activeProfileId } returns MutableStateFlow(1) },
            cacheStore = store,
            torboxApi = TorboxCloudLibraryProviderApi(mockk()),
            premiumizeApi = PremiumizeCloudLibraryProviderApi(premiumize)
        )
    }

    private fun listing(fileName: String): Response<PremiumizeItemListAllDto> =
        Response.success(
            PremiumizeItemListAllDto(
                status = "success",
                files = listOf(PremiumizeCloudFileDto(id = fileName, name = fileName, path = fileName))
            )
        )

    private fun item(name: String) = CloudLibraryItem(
        providerId = provider.id,
        providerName = provider.displayName,
        id = "file:$name",
        type = CloudLibraryItemType.File,
        name = name
    )

    private companion object {
        const val KEY = "premiumize-api-key"
        const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000
    }
}
