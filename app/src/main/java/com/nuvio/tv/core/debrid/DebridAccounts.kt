// Adapted from Nuvio Arc (ysosrs123/NuvioTV-Fork), core/debrid/DebridAccounts.kt.
package com.nuvio.tv.core.debrid

import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.data.remote.api.RealDebridApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

data class DebridAccountItem(
    val id: String,
    val hash: String?,
    val name: String?,
    val ready: Boolean,
    val sizeBytes: Long?
)

private class AccountSnapshot(val items: List<DebridAccountItem>, val atMs: Long)

/**
 * What is already in the Real-Debrid account. Real-Debrid has no "is this cached" call any more, so a
 * torrent already downloaded there is the one thing that can be shown as instantly playable without
 * adding anything. Reading the list also opens the connection to the service ahead of the first Play.
 */
@Singleton
class DebridAccounts @Inject constructor(
    private val dataStore: DebridSettingsDataStore,
    private val realDebridApi: RealDebridApi,
    private val realDebridAuth: RealDebridAuth
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val snapshots = HashMap<String, AccountSnapshot>()
    private val fetching = HashMap<String, Deferred<List<DebridAccountItem>?>>()

    /** Reads the account lists in the background. */
    fun warmUp() {
        scope.launch {
            val settings = dataStore.settings.first()
            if (!settings.canResolvePlayableLinks) return@launch
            DebridProviders.configuredResolverServices(settings)
                .filter { supportsAccountList(it.provider.id) }
                .forEach { account -> launch { items(account.provider.id, account.apiKey, WARM_MAX_AGE_MS) } }
        }
    }

    /** One read of an account list at a time: a second caller waits for the read already under way. */
    suspend fun items(providerId: String, stored: String, maxAgeMs: Long = LOOKUP_MAX_AGE_MS): List<DebridAccountItem>? {
        if (!supportsAccountList(providerId) || stored.isBlank()) return null
        val key = snapshotKey(providerId, stored)
        val read = mutex.withLock {
            snapshots[key]?.takeIf { System.currentTimeMillis() - it.atMs <= maxAgeMs }?.let { return it.items }
            fetching[key] ?: scope.async {
                try {
                    fetch(providerId, stored)?.also { fresh ->
                        mutex.withLock { snapshots[key] = AccountSnapshot(fresh, System.currentTimeMillis()) }
                    }
                } finally {
                    withContext(NonCancellable) { mutex.withLock { fetching.remove(key) } }
                }
            }.also { fetching[key] = it }
        }
        return read.await()
    }

    /** A ready entry for [hash], or null when the title is not in the account (or the list could not be read). */
    suspend fun findReady(providerId: String, stored: String, hash: String?): DebridAccountItem? {
        val normalized = hash?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        val list = items(providerId, stored) ?: return null
        return list.firstOrNull { it.ready && it.hash == normalized }
    }

    /** The hashes among [hashes] that are downloaded and ready in the account; null when the list could not be read. */
    suspend fun readyHashes(providerId: String, stored: String, hashes: Collection<String>): Map<String, DebridAccountItem>? {
        val list = items(providerId, stored) ?: return null
        val wanted = hashes.mapTo(HashSet()) { it.trim().lowercase() }
        return list.asSequence()
            .filter { it.ready && it.hash != null && it.hash in wanted }
            .associateBy { it.hash!! }
    }

    suspend fun invalidate(providerId: String, stored: String) {
        mutex.withLock { snapshots.remove(snapshotKey(providerId, stored)) }
    }

    private suspend fun fetch(providerId: String, stored: String): List<DebridAccountItem>? =
        try {
            when (providerId) {
                DebridProviders.REAL_DEBRID_ID -> fetchRealDebrid(stored)
                else -> null
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }

    private suspend fun fetchRealDebrid(stored: String): List<DebridAccountItem>? {
        val response = realDebridAuth.call(stored) { auth ->
            realDebridApi.listTorrents(auth, limit = REAL_DEBRID_LIST_LIMIT)
        } ?: return null
        if (response.code() == 204) return emptyList()
        if (!response.isSuccessful) {
            response.errorBody()?.close()
            return null
        }
        return response.body().orEmpty().mapNotNull { torrent ->
            val id = torrent.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            DebridAccountItem(
                id = id,
                hash = torrent.hash?.trim()?.lowercase(),
                name = torrent.filename,
                ready = torrent.status.equals("downloaded", ignoreCase = true),
                sizeBytes = torrent.bytes
            )
        }
    }

    private fun snapshotKey(providerId: String, stored: String): String =
        providerId + "|" + stored.trim().hashCode().toString(16)

    companion object {
        const val LOOKUP_MAX_AGE_MS = 3L * 60L * 1000L
        const val WARM_MAX_AGE_MS = 60L * 1000L
        private const val REAL_DEBRID_LIST_LIMIT = 500

        fun supportsAccountList(providerId: String?): Boolean =
            providerId == DebridProviders.REAL_DEBRID_ID
    }
}
