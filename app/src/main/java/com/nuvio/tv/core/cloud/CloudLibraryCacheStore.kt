package com.nuvio.tv.core.cloud

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.nuvio.tv.core.debrid.DebridProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Last successful Cloud Library list per profile, provider and account, in memory and on disk.
 *
 * The account is identified by a hash prefix of its API key, so another account can never read a
 * list. The file holds ids, names, sizes and the save date (plus the item type and playable flag
 * needed to open an entry) and never a URL or key. Lists older than seven days are dropped.
 * Storage errors are swallowed: the cache must never break a refresh.
 */
@Singleton
class CloudLibraryCacheStore internal constructor(
    private val store: DataStore<Preferences>,
    private val nowMs: () -> Long
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        store = PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
        ) {
            context.preferencesDataStoreFile(FILE_NAME)
        },
        nowMs = System::currentTimeMillis
    )

    private data class Entry(val savedAtMs: Long, val items: List<CloudLibraryItem>)

    private val memory = ConcurrentHashMap<String, Entry>()

    /** The cached list, or null when this account has none that is recent enough. */
    suspend fun load(profileId: Int, provider: DebridProvider, apiKey: String): List<CloudLibraryItem>? {
        val key = cacheKey(profileId, provider, apiKey)
        val entry = memory[key] ?: readFromDisk(key, provider)?.let { memory.putIfAbsent(key, it) ?: it }
        if (entry == null) return null
        if (isExpired(entry.savedAtMs)) {
            memory.remove(key, entry)
            return null
        }
        return entry.items
    }

    suspend fun save(
        profileId: Int,
        provider: DebridProvider,
        apiKey: String,
        items: List<CloudLibraryItem>
    ) {
        val key = cacheKey(profileId, provider, apiKey)
        val savedAtMs = nowMs()
        memory[key] = Entry(savedAtMs, items.map { it.withoutRenewableLinks() })
        ignoringStorageErrors {
            val value = withContext(Dispatchers.Default) { "$savedAtMs\n${encode(items)}" }
            store.edit { preferences ->
                preferences.asMap().keys
                    .filter { stored -> isExpired(savedAt(preferences[stringPreferencesKey(stored.name)])) }
                    .forEach { stored -> preferences.remove(stringPreferencesKey(stored.name)) }
                preferences[stringPreferencesKey(key)] = value
            }
        }
    }

    private suspend fun readFromDisk(key: String, provider: DebridProvider): Entry? =
        ignoringStorageErrors {
            val preferenceKey = stringPreferencesKey(key)
            val value = store.data.first()[preferenceKey] ?: return@ignoringStorageErrors null
            val savedAtMs = savedAt(value)
            if (isExpired(savedAtMs)) {
                // Re-check inside the edit so a list saved meanwhile is not removed.
                store.edit { preferences ->
                    if (preferences[preferenceKey] == value) preferences.remove(preferenceKey)
                }
                return@ignoringStorageErrors null
            }
            withContext(Dispatchers.Default) {
                Entry(savedAtMs, decode(value.substringAfter('\n'), provider))
            }
        }

    private fun isExpired(savedAtMs: Long): Boolean = nowMs() - savedAtMs > MAX_AGE_MS

    private fun savedAt(value: String?): Long = value?.substringBefore('\n')?.toLongOrNull() ?: 0L

    private inline fun <T> ignoringStorageErrors(block: () -> T): T? =
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

    /** A direct link goes stale; with a file id the provider can issue a fresh one on play. */
    private fun CloudLibraryItem.withoutRenewableLinks(): CloudLibraryItem =
        copy(files = files.map { file -> if (file.id.isNullOrBlank()) file else file.copy(playbackUrl = null) })

    private fun encode(items: List<CloudLibraryItem>): String =
        JsonArray().apply {
            items.forEach { item ->
                add(
                    JsonObject().apply {
                        addProperty("id", item.id)
                        addProperty("type", item.type.name)
                        addProperty("name", item.name.withoutUrl())
                        item.sizeBytes?.let { addProperty("size", it) }
                        add(
                            "files",
                            JsonArray().apply {
                                item.files.forEach { file ->
                                    add(
                                        JsonObject().apply {
                                            file.id?.let { addProperty("id", it) }
                                            addProperty("name", file.name.withoutUrl())
                                            file.sizeBytes?.let { addProperty("size", it) }
                                            addProperty("playable", file.playable)
                                        }
                                    )
                                }
                            }
                        )
                    }
                )
            }
        }.toString()

    private fun decode(json: String, provider: DebridProvider): List<CloudLibraryItem> =
        JsonParser.parseString(json).asJsonArray.map { element ->
            val item = element.asJsonObject
            CloudLibraryItem(
                providerId = provider.id,
                providerName = provider.displayName,
                id = item.get("id").asString,
                type = CloudLibraryItemType.valueOf(item.get("type").asString),
                name = item.get("name").asString,
                sizeBytes = item.get("size")?.asLong,
                files = item.getAsJsonArray("files").map { fileElement ->
                    val file = fileElement.asJsonObject
                    CloudLibraryFile(
                        id = file.get("id")?.asString,
                        name = file.get("name").asString,
                        sizeBytes = file.get("size")?.asLong,
                        playable = file.get("playable").asBoolean
                    )
                }
            )
        }

    /** Providers can name a web download after its source link, which must not reach the disk. */
    private fun String.withoutUrl(): String {
        if (!contains("://")) return this
        return substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
    }

    private fun cacheKey(profileId: Int, provider: DebridProvider, apiKey: String): String =
        "$profileId|${provider.id}|${fingerprint(apiKey)}"

    private fun fingerprint(apiKey: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(apiKey.toByteArray(Charsets.UTF_8))
            .take(FINGERPRINT_BYTES)
            .joinToString("") { byte -> "%02x".format(byte) }

    private companion object {
        const val FILE_NAME = "cloud_library_cache"
        const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        const val FINGERPRINT_BYTES = 8
    }
}
