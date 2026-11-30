package com.nuvio.tv.core.streams

import com.nuvio.tv.core.usenet.BuiltInUsenetOrder
import com.nuvio.tv.core.usenet.UsenetSourceSettings
import com.nuvio.tv.data.mediaserver.ServerStreams
import com.nuvio.tv.domain.model.enabledAddons
import com.nuvio.tv.domain.repository.AddonRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** What [com.nuvio.tv.core.player.StreamAutoPlaySelector] needs to know about one title's sources. */
data class PrefetchSourceOrdering(
    val installedAddonNames: Set<String>,
    val sourceOrder: List<String>,
    val preferredNames: Set<String>
)

/** Orders a speculative search's sources the way the stream screen orders them for Play. */
@Singleton
class PrefetchSourceCatalog @Inject constructor(
    private val addonRepository: AddonRepository,
    private val usenetSourceSettings: UsenetSourceSettings,
    private val serverStreams: ServerStreams
) {
    suspend fun ordering(type: String, videoId: String): PrefetchSourceOrdering {
        val addons = if (serverStreams.isNativeRequest(videoId)) {
            emptyList()
        } else {
            addonRepository.getInstalledAddons().first().enabledAddons()
        }
        val usenetAddonsAbove = withContext(Dispatchers.IO) {
            runCatching { usenetSourceSettings.read().addonsAbove }.getOrNull()
        }
        return PrefetchSourceOrdering(
            installedAddonNames = addons.mapTo(linkedSetOf()) { it.displayName },
            sourceOrder = BuiltInUsenetOrder.sourceOrder(addons, usenetAddonsAbove),
            preferredNames = serverStreams.preferredSourceNames(type, videoId)
        )
    }
}
