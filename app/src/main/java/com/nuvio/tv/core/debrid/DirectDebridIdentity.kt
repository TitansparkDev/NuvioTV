package com.nuvio.tv.core.debrid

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
