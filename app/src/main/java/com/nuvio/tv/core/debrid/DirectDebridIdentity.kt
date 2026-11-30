package com.nuvio.tv.core.debrid

import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamClientResolve

/**
 * What is needed to ask a debrid provider for a fresh link to the same file. It never holds an API
 * key, so it may be stored.
 */
data class DirectDebridIdentity(
    val provider: String,
    val infoHash: String,
    val fileIdx: Int? = null,
    val filename: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val torrentId: Long? = null,
    val fileId: Long? = null
)

/** True when this stream's URL, once it has one, is a debrid delivery link that expires. */
fun Stream.hasDebridDeliveryLink(): Boolean = debridResolved || isDirectDebrid()

internal fun directDebridIdentityOf(
    stream: Stream,
    providerId: String,
    season: Int?,
    episode: Int?,
    filename: String? = null
): DirectDebridIdentity? {
    val resolve = stream.clientResolve
    val infoHash = stream.getEffectiveInfoHash()
        ?: resolve?.magnetUri?.let { MAGNET_INFO_HASH.find(it)?.groupValues?.get(1) }
        ?: return null
    return DirectDebridIdentity(
        provider = providerId,
        infoHash = infoHash,
        fileIdx = stream.getEffectiveFileIdx(),
        filename = filename?.takeIf { it.isNotBlank() }
            ?: stream.behaviorHints?.filename
            ?: resolve?.filename,
        season = season ?: resolve?.season,
        episode = episode ?: resolve?.episode
    )
}

private val MAGNET_INFO_HASH = Regex("urn:btih:([A-Za-z0-9]{32,40})")

/** A cached debrid result for this file, in the form [DirectDebridResolver.resolve] takes. */
internal fun DirectDebridIdentity.toDirectDebridStream(providerId: String = provider): Stream = Stream(
    name = filename,
    title = filename,
    description = null,
    url = null,
    ytId = null,
    infoHash = null,
    fileIdx = null,
    externalUrl = null,
    behaviorHints = null,
    addonName = DebridProviders.instantName(providerId),
    addonLogo = null,
    clientResolve = StreamClientResolve(
        type = "debrid",
        infoHash = infoHash,
        fileIdx = fileIdx,
        magnetUri = "magnet:?xt=urn:btih:$infoHash",
        sources = null,
        torrentName = null,
        filename = filename,
        mediaType = null,
        mediaId = null,
        mediaOnlyId = null,
        title = null,
        season = season,
        episode = episode,
        service = providerId,
        serviceIndex = null,
        serviceExtension = null,
        isCached = true,
        stream = null
    )
)
