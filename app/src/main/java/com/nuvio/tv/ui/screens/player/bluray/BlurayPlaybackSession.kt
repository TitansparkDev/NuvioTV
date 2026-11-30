// Adapted from NuvioMobile-Enhanced (GPL-3.0), composeApp/src/androidMain/kotlin/com/nuvio/app/features/player/bluray/BlurayPlaybackSession.kt
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player.bluray

import android.util.Log
import androidx.media3.datasource.DataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** One ISO stream's disc, read once however often the player rebuilds its media source. */
internal class BlurayPlaybackSession(
    private val sourceUrl: String,
    private val headers: Map<String, String>,
    /** Plain requests for the disc's structure: small reads that read-ahead would only slow. */
    val metadataFactory: DataSource.Factory,
) {
    private val mutex = Mutex()

    @Volatile
    private var disc: BlurayDisc? = null

    fun matches(url: String, requestHeaders: Map<String, String>): Boolean =
        url == sourceUrl && requestHeaders == headers

    /** The disc in the image, or null when it cannot be read. A failure is not kept. */
    suspend fun resolve(): BlurayDisc? = mutex.withLock {
        disc ?: withTimeoutOrNull(RESOLVE_TIMEOUT_MS) {
            runInterruptible(Dispatchers.IO) {
                runCatching { BlurayDiscResolver.fromIso(sourceUrl, metadataFactory) }
                    .onFailure { Log.w(TAG, "disc resolve failed: ${it.javaClass.simpleName}") }
                    .getOrNull()
            }
        }?.also { found ->
            disc = found
            Log.i(TAG, "playing Blu-ray title ${found.feature.name} (${found.titles.size} titles)")
        }
    }

    private companion object {
        const val TAG = "BlurayPlayback"
        const val RESOLVE_TIMEOUT_MS = 45_000L
    }
}
