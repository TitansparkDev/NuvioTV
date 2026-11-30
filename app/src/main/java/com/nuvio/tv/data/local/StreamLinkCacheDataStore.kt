package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.debrid.DirectDebridIdentity
import com.nuvio.tv.core.profile.ProfileManager
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

data class CachedStreamLink(
    val url: String,
    val streamName: String,
    val headers: Map<String, String>,
    val cachedAtMs: Long,
    val filename: String? = null,
    val videoHash: String? = null,
    val videoSize: Long? = null,
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val sources: List<String>? = null,
    val bingeGroup: String? = null,
    val contentLanguage: String? = null,
    val year: String? = null,
    /** A built-in Usenet release: opened again from its NZB, with its title and post time. */
    val nzbUrl: String? = null,
    val releaseTitle: String? = null,
    val publishedAt: Long? = null,
    val audioDelayMs: Int? = null,
    val audioDelayLanguage: String? = null,
    val clearKeys: String? = null,
    val addonName: String? = null,
    val addonLogo: String? = null,
    val streamDescription: String? = null,
    /** The season and episode the Usenet release was searched by, when the episode's own numbering differs. */
    val usenetSeason: Int? = null,
    val usenetEpisode: Int? = null,
    /** When [url] was obtained. Rewriting only metadata keeps it; 0 on entries saved before it was recorded. */
    val issuedAtMs: Long = 0L,
    /** The add-on or stream URL before any redirect. */
    val originalUrl: String? = null,
    /** Set when [url] is a debrid delivery link: it is resolved again from this, never replayed. */
    val directDebrid: DirectDebridIdentity? = null
)

/** Decides how a saved link may be reused, and what a rewrite of it keeps. */
object StreamLinkReusePolicy {
    /** The longest a link is reused when it was saved from another host than [CachedStreamLink.originalUrl]. */
    const val REDIRECTED_LINK_MAX_AGE_MS = 2L * 60L * 60L * 1000L

    sealed interface Decision {
        /** Open [url] again. It is blank for a torrent or Usenet release, which is opened from its identity. */
        data class Replay(val url: String) : Decision

        /** Ask the debrid provider for a new link to the same file. */
        data class Resolve(val identity: DirectDebridIdentity) : Decision

        data object Expired : Decision
    }

    /** [maxAgeMs] is the user's "reuse last link" window. */
    fun decide(entry: CachedStreamLink, maxAgeMs: Long, nowMs: Long): Decision {
        val identity = entry.directDebrid
        val redirected = isFromAnotherHost(entry.url, entry.originalUrl)
        if (entry.issuedAtMs <= 0L && (identity != null || redirected)) return Decision.Expired
        // Other entries saved before the issue time was recorded are dated by when they were saved.
        val obtainedAtMs = if (entry.issuedAtMs > 0L) entry.issuedAtMs else entry.cachedAtMs
        val limitMs = if (redirected && identity == null) minOf(maxAgeMs, REDIRECTED_LINK_MAX_AGE_MS) else maxAgeMs
        if (obtainedAtMs <= 0L || limitMs <= 0L || nowMs - obtainedAtMs >= limitMs) return Decision.Expired
        if (identity != null) return Decision.Resolve(identity)
        return Decision.Replay(entry.originalUrl ?: entry.url)
    }

    /** [entry] with the video hash and size found during playback. Its link and issue time are unchanged. */
    fun withVideoMetadata(entry: CachedStreamLink, videoHash: String?, videoSize: Long?): CachedStreamLink =
        entry.copy(videoHash = videoHash ?: entry.videoHash, videoSize = videoSize ?: entry.videoSize)

    /**
     * Whether [entry] was saved for what is playing: the torrent [torrentInfoHash] when set,
     * otherwise [playingUrl]. [asPlayed] turns a saved URL into the form the player opens.
     */
    fun isSavedFor(
        entry: CachedStreamLink,
        playingUrl: String,
        torrentInfoHash: String?,
        asPlayed: (url: String, headers: Map<String, String>) -> String
    ): Boolean {
        if (torrentInfoHash != null) {
            return entry.url.isBlank() && entry.infoHash.equals(torrentInfoHash, ignoreCase = true)
        }
        return listOfNotNull(entry.url, entry.originalUrl).any { saved ->
            saved.isNotBlank() && (saved == playingUrl || asPlayed(saved, entry.headers) == playingUrl)
        }
    }

    data class LinkOrigin(val originalUrl: String, val issuedAtMs: Long)

    /**
     * What the entry saved for [newUrl] keeps after a redirect away from [requestedUrl]. [previous]
     * is the entry saved until now, if any.
     */
    fun afterRedirect(
        previous: CachedStreamLink?,
        requestedUrl: String,
        newUrl: String,
        nowMs: Long
    ): LinkOrigin {
        val unchanged = previous?.takeIf { it.url == newUrl }
        val samePlayback = previous?.takeIf {
            unchanged != null || it.url == requestedUrl || it.originalUrl == requestedUrl
        }
        val originalUrl = when {
            samePlayback == null -> requestedUrl
            // A debrid delivery link is not an add-on URL that can be opened again later.
            samePlayback.directDebrid != null -> newUrl
            else -> samePlayback.originalUrl ?: requestedUrl
        }
        return LinkOrigin(originalUrl, unchanged?.issuedAtMs ?: nowMs)
    }

    private fun isFromAnotherHost(url: String, originalUrl: String?): Boolean {
        if (originalUrl == null || url.isBlank() || url == originalUrl) return false
        val host = url.toHttpUrlOrNull()?.host ?: return true
        return host != originalUrl.toHttpUrlOrNull()?.host
    }
}

@Singleton
class StreamLinkCacheDataStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    companion object {
        private const val FEATURE = "stream_link_cache"
        private const val PREF_PREFIX = "stream_link_"
    }

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    suspend fun save(
        contentKey: String,
        url: String,
        streamName: String,
        headers: Map<String, String>?,
        filename: String? = null,
        videoHash: String? = null,
        videoSize: Long? = null,
        infoHash: String? = null,
        fileIdx: Int? = null,
        sources: List<String>? = null,
        bingeGroup: String? = null,
        contentLanguage: String? = null,
        year: String? = null,
        nzbUrl: String? = null,
        releaseTitle: String? = null,
        publishedAt: Long? = null,
        audioDelayMs: Int? = null,
        audioDelayLanguage: String? = null,
        clearKeys: String? = null,
        addonName: String? = null,
        addonLogo: String? = null,
        streamDescription: String? = null,
        usenetSeason: Int? = null,
        usenetEpisode: Int? = null,
        originalUrl: String? = null,
        directDebrid: DirectDebridIdentity? = null,
        /** Null for a link obtained just now. */
        issuedAtMs: Long? = null
    ) {
        // Loopback Usenet capabilities expire with the playback process; the release is kept instead.
        if (com.nuvio.tv.core.usenet.UsenetSidecar.isSessionUrl(url)) return
        val now = System.currentTimeMillis()
        val payload = encode(
            CachedStreamLink(
                url = url,
                streamName = streamName,
                headers = headers.orEmpty(),
                cachedAtMs = now,
                filename = filename,
                videoHash = videoHash,
                videoSize = videoSize,
                infoHash = infoHash,
                fileIdx = fileIdx,
                sources = sources,
                bingeGroup = bingeGroup,
                contentLanguage = contentLanguage,
                year = year,
                nzbUrl = nzbUrl,
                releaseTitle = releaseTitle,
                publishedAt = publishedAt,
                audioDelayMs = audioDelayMs,
                audioDelayLanguage = audioDelayLanguage,
                clearKeys = clearKeys,
                addonName = addonName,
                addonLogo = addonLogo,
                streamDescription = streamDescription,
                usenetSeason = usenetSeason,
                usenetEpisode = usenetEpisode,
                issuedAtMs = issuedAtMs ?: now,
                originalUrl = originalUrl,
                directDebrid = directDebrid
            )
        )

        store().edit { prefs ->
            prefs[cachePrefKey(contentKey)] = payload
        }
    }

    suspend fun remove(contentKey: String) {
        store().edit { prefs ->
            prefs.remove(cachePrefKey(contentKey))
        }
    }

    /** The saved entry whatever its age, for a rewrite that has to keep parts of it. */
    suspend fun get(contentKey: String): CachedStreamLink? =
        store().data.first()[cachePrefKey(contentKey)]?.let(::decode)

    /**
     * The saved entry while [StreamLinkReusePolicy] still allows reusing it; the policy says how.
     * An entry that has expired or cannot be read is removed.
     */
    suspend fun getValid(contentKey: String, maxAgeMs: Long): CachedStreamLink? {
        if (maxAgeMs <= 0L) return null

        val key = cachePrefKey(contentKey)
        val raw = store().data.first()[key] ?: return null

        val valid = decode(raw)?.takeIf {
            StreamLinkReusePolicy.decide(it, maxAgeMs, System.currentTimeMillis()) !=
                StreamLinkReusePolicy.Decision.Expired
        }

        if (valid == null) {
            store().edit { mutablePrefs ->
                mutablePrefs.remove(key)
            }
        }

        return valid
    }

    /**
     * Adds the video hash and size to the entry for [contentKey] when [isForPlayback] accepts it.
     * Nothing else changes, and no entry is created.
     */
    suspend fun updateVideoMetadata(
        contentKey: String,
        videoHash: String?,
        videoSize: Long?,
        isForPlayback: (CachedStreamLink) -> Boolean
    ) {
        val key = cachePrefKey(contentKey)
        store().edit { prefs ->
            val entry = prefs[key]?.let(::decode)?.takeIf(isForPlayback) ?: return@edit
            prefs[key] = encode(StreamLinkReusePolicy.withVideoMetadata(entry, videoHash, videoSize))
        }
    }

    private fun encode(entry: CachedStreamLink): String = JSONObject().apply {
        entry.nzbUrl?.let { put("nzbUrl", it) }
        entry.releaseTitle?.let { put("releaseTitle", it) }
        entry.publishedAt?.let { put("publishedAt", it) }
        put("url", entry.url)
        put("streamName", entry.streamName)
        put("cachedAtMs", entry.cachedAtMs)
        put("issuedAtMs", entry.issuedAtMs)
        put("originalUrl", entry.originalUrl)
        entry.directDebrid?.let { put("directDebrid", encodeIdentity(it)) }
        put("headers", JSONObject(entry.headers))
        put("filename", entry.filename)
        put("videoHash", entry.videoHash)
        entry.videoSize?.let { put("videoSize", it) }
        put("infoHash", entry.infoHash)
        entry.fileIdx?.let { put("fileIdx", it) }
        entry.sources?.let { put("sources", JSONArray(it)) }
        entry.bingeGroup?.let { put("bingeGroup", it) }
        entry.contentLanguage?.let { put("contentLanguage", it) }
        entry.year?.let { put("year", it) }
        entry.audioDelayMs?.let { put("audioDelayMs", it) }
        entry.audioDelayLanguage?.let { put("audioDelayLanguage", it) }
        entry.clearKeys?.let { put("clearKeys", it) }
        entry.addonName?.let { put("addonName", it) }
        entry.addonLogo?.let { put("addonLogo", it) }
        entry.streamDescription?.let { put("streamDescription", it) }
        entry.usenetSeason?.let { put("usenetSeason", it) }
        entry.usenetEpisode?.let { put("usenetEpisode", it) }
    }.toString()

    /** Null when the entry cannot be read or has nothing to play. */
    private fun decode(raw: String): CachedStreamLink? = runCatching {
        val json = JSONObject(raw)

        val headersJson = json.optJSONObject("headers")
        val headers = buildMap {
            headersJson?.keys()?.forEach { headerKey ->
                put(headerKey, headersJson.optString(headerKey, ""))
            }
        }.filterValues { it.isNotEmpty() }

        val url = json.optString("url", "")
        val streamName = json.optString("streamName", "")
        val infoHash = json.optString("infoHash", "").ifBlank { null }
        val nzbUrl = json.optString("nzbUrl", "").ifBlank { null }
        // Accept entry if it has either a real URL (HTTP stream), an infoHash (torrent
        // stream) or an NZB (Usenet release); the last two are opened again on each playback.
        if (streamName.isBlank() || (url.isBlank() && infoHash == null && nzbUrl == null)) return@runCatching null

        // An unreadable identity drops the entry: without it the debrid link would be replayed.
        val directDebrid = if (json.has("directDebrid")) {
            json.optJSONObject("directDebrid")?.let(::decodeIdentity) ?: return@runCatching null
        } else {
            null
        }

        val sourcesJson = json.optJSONArray("sources")
        val sources = sourcesJson?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optString(i).takeIf { it.isNotEmpty() }
            }
        }?.takeIf { it.isNotEmpty() }

        CachedStreamLink(
            url = url,
            streamName = streamName,
            headers = headers,
            cachedAtMs = json.optLong("cachedAtMs", 0L),
            filename = json.optString("filename", "").ifBlank { null },
            videoHash = json.optString("videoHash", "").ifBlank { null },
            videoSize = json.optLong("videoSize", -1L).takeIf { it >= 0L },
            infoHash = infoHash,
            fileIdx = if (json.has("fileIdx")) json.optInt("fileIdx", -1).takeIf { it >= 0 } else null,
            sources = sources,
            bingeGroup = json.optString("bingeGroup", "").ifBlank { null },
            contentLanguage = json.optString("contentLanguage", "").ifBlank { null },
            year = json.optString("year", "").ifBlank { null },
            nzbUrl = nzbUrl,
            releaseTitle = json.optString("releaseTitle", "").ifBlank { null },
            publishedAt = json.optLong("publishedAt", 0L).takeIf { it > 0L },
            audioDelayMs = if (json.has("audioDelayMs")) json.optInt("audioDelayMs") else null,
            audioDelayLanguage = json.optString("audioDelayLanguage", "").ifBlank { null },
            clearKeys = json.optString("clearKeys", "").ifBlank { null },
            addonName = json.optString("addonName", "").ifBlank { null },
            addonLogo = json.optString("addonLogo", "").ifBlank { null },
            streamDescription = json.optString("streamDescription", "").ifBlank { null },
            usenetSeason = if (json.has("usenetSeason")) json.optInt("usenetSeason", -1).takeIf { it >= 0 } else null,
            usenetEpisode = if (json.has("usenetEpisode")) json.optInt("usenetEpisode", -1).takeIf { it >= 1 } else null,
            issuedAtMs = json.optLong("issuedAtMs", 0L),
            originalUrl = json.optString("originalUrl", "").ifBlank { null },
            directDebrid = directDebrid
        )
    }.getOrNull()

    private fun encodeIdentity(identity: DirectDebridIdentity): JSONObject = JSONObject().apply {
        put("provider", identity.provider)
        put("infoHash", identity.infoHash)
        identity.fileIdx?.let { put("fileIdx", it) }
        put("filename", identity.filename)
        identity.season?.let { put("season", it) }
        identity.episode?.let { put("episode", it) }
        identity.torrentId?.let { put("torrentId", it) }
        identity.fileId?.let { put("fileId", it) }
    }

    private fun decodeIdentity(json: JSONObject): DirectDebridIdentity? {
        fun int(name: String) = if (json.has(name)) json.optInt(name, -1).takeIf { it >= 0 } else null
        fun long(name: String) = if (json.has(name)) json.optLong(name, -1L).takeIf { it >= 0L } else null
        return DirectDebridIdentity(
            provider = json.optString("provider", "").ifBlank { null } ?: return null,
            infoHash = json.optString("infoHash", "").ifBlank { null } ?: return null,
            fileIdx = int("fileIdx"),
            filename = json.optString("filename", "").ifBlank { null },
            season = int("season"),
            episode = int("episode"),
            torrentId = long("torrentId"),
            fileId = long("fileId")
        )
    }

    /**
     * Rewrites the release links kept by earlier versions with [withoutKeys], which takes the
     * indexer API keys out of a link. Entries it leaves unchanged are not written again.
     */
    suspend fun rewriteNzbUrls(withoutKeys: (String) -> String) {
        val changed = store().data.first().asMap().mapNotNull { (key, value) ->
            val raw = (value as? String)?.takeIf { key.name.startsWith(PREF_PREFIX) && it.contains("\"nzbUrl\"") }
                ?: return@mapNotNull null
            runCatching {
                val json = JSONObject(raw)
                val kept = json.optString("nzbUrl", "").takeIf { it.isNotBlank() } ?: return@runCatching null
                val rewritten = withoutKeys(kept)
                if (rewritten == kept) null else kotlin.Pair(stringPreferencesKey(key.name), json.put("nzbUrl", rewritten).toString())
            }.getOrNull()
        }
        if (changed.isEmpty()) return
        store().edit { prefs ->
            // Only entries still as they were read: one saved meanwhile is already without its key.
            changed.forEach { (key, value) -> if (prefs[key] != null) prefs[key] = value }
        }
    }

    private fun cachePrefKey(contentKey: String): Preferences.Key<String> {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(contentKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return stringPreferencesKey("$PREF_PREFIX$digest")
    }
}
