package com.nuvio.tv.core.streams

import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.Locale

data class PlaybackWarmupEntry(val finalUrl: String, val totalLength: Long, val createdAtMs: Long)

object PlaybackWarmupStore {
    private const val MAX_ENTRIES = 16
    private const val TTL_MS = 10 * 60 * 1000L
    internal var nowMs: () -> Long = System::currentTimeMillis
    private val entries = object : LinkedHashMap<String, PlaybackWarmupEntry>(MAX_ENTRIES, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PlaybackWarmupEntry>?) = size > MAX_ENTRIES
    }

    /** Headers the player or the transport adds per request; they do not select what is served. */
    private val PER_REQUEST_HEADERS = setOf("range", "icy-metadata")

    /**
     * Identifies a request's headers in the keys of warmed links and byte windows. Name case, order,
     * surrounding space, blank entries and per-request headers make no difference.
     */
    fun headerFingerprint(headers: Map<String, String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        headers.entries
            .map { (name, value) -> name.trim().lowercase(Locale.ROOT) to value.trim() }
            .filter { (name, value) -> name.isNotEmpty() && value.isNotEmpty() && name !in PER_REQUEST_HEADERS }
            .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
            .forEach { (name, value) ->
                digest.update(name.toByteArray()); digest.update(0); digest.update(value.toByteArray()); digest.update(0)
            }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun key(url: String, headers: Map<String, String>): String = "$url|${headerFingerprint(headers)}"

    @Synchronized fun put(originalUrl: String, headers: Map<String, String>, entry: PlaybackWarmupEntry) { entries[key(originalUrl, headers)] = entry }
    @Synchronized fun effectiveUrl(originalUrl: String, headers: Map<String, String>): String {
        val k = key(originalUrl, headers); val entry = entries[k] ?: return originalUrl
        if (nowMs() - entry.createdAtMs >= TTL_MS) { entries.remove(k); return originalUrl }
        return entry.finalUrl
    }
    /** True when [originalUrl] with [headers] was warmed recently enough to still be used. */
    @Synchronized fun isWarmed(originalUrl: String, headers: Map<String, String>): Boolean {
        val entry = entries[key(originalUrl, headers)] ?: return false
        return nowMs() - entry.createdAtMs < TTL_MS
    }
    @Synchronized fun invalidate(originalUrl: String, headers: Map<String, String>) { entries.remove(key(originalUrl, headers)) }
    @Synchronized fun clear() = entries.clear()
}
