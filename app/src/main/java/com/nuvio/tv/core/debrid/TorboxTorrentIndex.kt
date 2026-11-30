package com.nuvio.tv.core.debrid

import android.os.SystemClock
import com.nuvio.tv.data.remote.dto.TorboxTorrentFileDto
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

private const val TORBOX_INDEX_TTL_MS = 24L * 60L * 60L * 1000L
private const val TORBOX_INDEX_MAX_ENTRIES = 1_024

/**
 * What is known about one torrent under one TorBox account. [torrentId] is null while only the file
 * list is known (from `checkcached`), so the torrent has not been seen in the account's library.
 */
data class TorboxTorrentIndexEntry(
    val torrentId: Int?,
    val files: List<TorboxTorrentFileDto>,
    val cachedAtMs: Long
)

/**
 * In-memory index of TorBox torrent and file ids, so a link can be requested with one call. Entries
 * are keyed by [torboxTorrentKey] and live for 24 hours or until the process ends. File lists are
 * only kept when every file has an id: a partial list would shift positional file selection.
 */
@Singleton
class TorboxTorrentIndex @Inject constructor() {
    internal var nowMs: () -> Long = SystemClock::elapsedRealtime

    private val entries = LinkedHashMap<String, TorboxTorrentIndexEntry>(16, 0.75f, true)

    @Synchronized
    fun get(torrentKey: String): TorboxTorrentIndexEntry? {
        val entry = entries[torrentKey] ?: return null
        if (nowMs() - entry.cachedAtMs in 0 until TORBOX_INDEX_TTL_MS) return entry
        entries.remove(torrentKey)
        return null
    }

    /** Records a `createtorrent` or `mylist` answer. Without files, a file list already known is kept. */
    @Synchronized
    fun putTorrent(torrentKey: String, torrentId: Int, files: List<TorboxTorrentFileDto>) {
        val knownFiles = get(torrentKey)
            ?.takeIf { it.torrentId == null || it.torrentId == torrentId }
            ?.files
            .orEmpty()
        store(torrentKey, TorboxTorrentIndexEntry(torrentId, files.takeIfAllHaveIds() ?: knownFiles, nowMs()))
    }

    /** Records a `checkcached` file list. It never replaces files that came with a torrent id. */
    @Synchronized
    fun putCachedFiles(torrentKey: String, files: List<TorboxTorrentFileDto>) {
        val usable = files.takeIfAllHaveIds() ?: return
        val current = get(torrentKey)
        when {
            current?.torrentId == null -> store(torrentKey, TorboxTorrentIndexEntry(null, usable, nowMs()))
            current.files.isEmpty() -> store(torrentKey, current.copy(files = usable))
        }
    }

    @Synchronized
    fun remove(torrentKey: String) {
        entries.remove(torrentKey)
    }

    private fun store(torrentKey: String, entry: TorboxTorrentIndexEntry) {
        entries[torrentKey] = entry
        while (entries.size > TORBOX_INDEX_MAX_ENTRIES) entries.remove(entries.keys.first())
    }

    private fun List<TorboxTorrentFileDto>.takeIfAllHaveIds(): List<TorboxTorrentFileDto>? =
        takeIf { files -> files.isNotEmpty() && files.all { it.id != null } }
}

/** Identifies a TorBox account without holding its API key. */
internal fun torboxAccountFingerprint(apiKey: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(apiKey.trim().toByteArray(Charsets.UTF_8))
        .take(16)
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

/** The account fingerprint plus lower-case info hash, or null when no info hash can be told. */
internal fun torboxTorrentKey(apiKey: String, infoHash: String?, magnetUri: String? = null): String? {
    val hash = infoHash?.trim()?.takeIf { it.isNotBlank() }
        ?: magnetUri?.let { MAGNET_INFO_HASH.find(it)?.groupValues?.get(1) }
        ?: return null
    return "${torboxAccountFingerprint(apiKey)}|${hash.lowercase()}"
}

private val MAGNET_INFO_HASH = Regex("xt=urn:btih:([A-Za-z0-9]+)", RegexOption.IGNORE_CASE)
