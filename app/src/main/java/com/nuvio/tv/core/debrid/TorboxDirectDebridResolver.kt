package com.nuvio.tv.core.debrid

import android.util.Log
import com.nuvio.tv.data.local.DebridSettingsDataStore
import android.os.SystemClock
import com.nuvio.tv.data.remote.api.TorboxApi
import com.nuvio.tv.data.remote.dto.TorboxControlTorrentRequestDto
import com.nuvio.tv.data.remote.dto.TorboxCreateTorrentDataDto
import com.nuvio.tv.data.remote.dto.TorboxEnvelopeDto
import com.nuvio.tv.data.remote.dto.TorboxTorrentFileDto
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamClientResolve
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Response
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TorboxResolver"
private const val MAX_ENVELOPE_TEXT_CHARS = 2_048
private const val TORBOX_LIBRARY_SYNC_INTERVAL_MS = 10L * 60L * 1000L
/** `mylist` returns at most this many torrents, so a full page may not be the whole library. */
private const val TORBOX_LIBRARY_PAGE_SIZE = 1_000
private const val TORBOX_SPECULATIVE_ADD_TTL_MS = 10L * 60L * 1000L
private const val TORBOX_MAX_RETRY_AFTER_SECONDS = 3L

/**
 * Makes a resolve speculative: a torrent it adds is deleted again unless it is played within ten
 * minutes. The deletion runs in [scope]; [onDeleted] receives the [torboxTorrentKey] afterwards.
 */
class TorboxSpeculativeCleanup(
    val scope: CoroutineScope,
    val onDeleted: suspend (torrentKey: String) -> Unit
)

@Singleton
class TorboxDirectDebridResolver @Inject constructor(
    private val dataStore: DebridSettingsDataStore,
    private val api: TorboxApi,
    private val fileSelector: TorboxFileSelector,
    private val index: TorboxTorrentIndex
) {
    internal var nowMs: () -> Long = SystemClock::elapsedRealtime

    private val libraries = ConcurrentHashMap<String, Library>()
    // Guards [playedTorrents] and [speculativeAdds].
    private val speculativeLock = Any()
    private val playedTorrents = mutableSetOf<String>()
    private val speculativeAdds = mutableMapOf<String, SpeculativeAdd>()

    suspend fun resolve(
        stream: Stream,
        season: Int?,
        episode: Int?,
        speculative: TorboxSpeculativeCleanup? = null
    ): DirectDebridResolveResult {
        val resolve = stream.clientResolve ?: return DirectDebridResolveResult.Error
        val apiKey = dataStore.settings.first().torboxApiKey.trim()
        if (apiKey.isBlank()) return DirectDebridResolveResult.MissingApiKey
        val request = request(apiKey, resolve, season, episode, speculative)
            ?: return DirectDebridResolveResult.Stale

        return guarded {
            val key = request.torrentKey
            if (key != null) {
                if (speculative == null) keepPlayed(key)
                if (index.get(key)?.torrentId == null) syncLibrary(apiKey)
            }
            resolveFromIndex(request)
        }
    }

    /**
     * A new link for a file resolved before: one `requestdl` with the ids from the index or from
     * [identity], and the cold path once if TorBox no longer knows them. [stream] describes the same
     * file and is resolved normally when no ids are known.
     */
    suspend fun renew(identity: DirectDebridIdentity, stream: Stream): DirectDebridResolveResult {
        val resolve = stream.clientResolve ?: return DirectDebridResolveResult.Error
        val apiKey = dataStore.settings.first().torboxApiKey.trim()
        if (apiKey.isBlank()) return DirectDebridResolveResult.MissingApiKey
        val request = request(apiKey, resolve, identity.season, identity.episode, speculative = null)
            ?: return DirectDebridResolveResult.Stale

        request.torrentKey?.let { keepPlayed(it) }
        val known = indexedFile(request)?.takeIf { it.torrentId != null } ?: identity.knownFile()
        val torrentId = known?.torrentId ?: return resolve(stream, identity.season, identity.episode)

        return guarded {
            val link = requestLink(request, torrentId, known.fileId)
            if (link.isStale()) {
                request.torrentKey?.let(index::remove)
                resolveCold(request, useIndexedFiles = false, hadTorrent = true)
            } else {
                link.toResult(known.filename, known.size)
            }
        }
    }

    /**
     * Marks a torrent as wanted for playback, so a speculative add of it is never deleted. Waits for
     * a deletion that has already started, so the caller does not use ids that are going away.
     */
    internal suspend fun keepPlayed(torrentKey: String) {
        val deletion = synchronized(speculativeLock) {
            playedTorrents += torrentKey
            val add = speculativeAdds[torrentKey]
            when {
                add == null -> null
                add.deleting -> add.job
                else -> {
                    speculativeAdds.remove(torrentKey)
                    add.job.cancel()
                    null
                }
            }
        }
        deletion?.join()
    }

    private fun request(
        apiKey: String,
        resolve: StreamClientResolve,
        season: Int?,
        episode: Int?,
        speculative: TorboxSpeculativeCleanup?
    ): TorboxRequest? {
        val magnet = resolve.magnetUri?.takeIf { it.isNotBlank() }
            ?: buildMagnetUri(resolve)
            ?: return null
        return TorboxRequest(
            apiKey = apiKey,
            magnet = magnet,
            torrentKey = torboxTorrentKey(apiKey, resolve.infoHash, magnet),
            resolve = resolve,
            season = season,
            episode = episode,
            speculative = speculative
        )
    }

    private suspend fun guarded(block: suspend () -> DirectDebridResolveResult): DirectDebridResolveResult =
        try {
            block()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            // The message is left out: it can carry a request URL, which holds the key.
            Log.w(TAG, "resolve: failed with ${error::class.simpleName}")
            DirectDebridResolveResult.Error
        }

    private suspend fun resolveFromIndex(request: TorboxRequest): DirectDebridResolveResult {
        val hadTorrent = request.torrentKey?.let { index.get(it)?.torrentId } != null
        val known = indexedFile(request)
        val torrentId = known?.torrentId
            ?: return resolveCold(request, useIndexedFiles = true, hadTorrent = hadTorrent)
        val link = requestLink(request, torrentId, known.fileId)
        if (!link.isStale()) return link.toResult(known.filename, known.size)
        request.torrentKey?.let(index::remove)
        return resolveCold(request, useIndexedFiles = false, hadTorrent = hadTorrent)
    }

    /** `createtorrent`, then the files it returned, a `checkcached` file list, or one `mylist`. */
    private suspend fun resolveCold(
        request: TorboxRequest,
        useIndexedFiles: Boolean,
        hadTorrent: Boolean
    ): DirectDebridResolveResult {
        val create = retryTorboxRateLimit {
            api.createTorrent(
                authorization = request.authorization,
                magnet = request.magnet.toTextPart(),
                addOnlyIfCached = "true".toTextPart(),
                allowZip = "false".toTextPart()
            )
        }
        val torrentId = create.extractTorrentId() ?: return create.toFailureResult("createTorrent")
        trackCreatedTorrent(request, torrentId, hadTorrent)
        val key = request.torrentKey

        val createdFiles = create.body()?.data?.files.orEmpty()
        if (createdFiles.isNotEmpty() && createdFiles.all { it.id != null }) {
            key?.let { index.putTorrent(it, torrentId, createdFiles) }
            return linkFromFiles(request, torrentId, createdFiles)
        }

        if (key != null) {
            index.putTorrent(key, torrentId, emptyList())
            val listed = if (useIndexedFiles) indexedFile(request) else null
            if (listed != null) {
                val link = requestLink(request, torrentId, listed.fileId)
                if (!link.isStale()) return link.toResult(listed.filename, listed.size)
                index.remove(key)
            }
        }

        val torrent = retryTorboxRateLimit {
            api.getTorrent(authorization = request.authorization, id = torrentId, bypassCache = true)
        }
        if (!torrent.isSuccessful) return torrent.toFailureResult("getTorrent")
        val files = torrent.body()?.data?.files.orEmpty()
        key?.let { index.putTorrent(it, torrentId, files) }
        return linkFromFiles(request, torrentId, files)
    }

    private suspend fun linkFromFiles(
        request: TorboxRequest,
        torrentId: Int,
        files: List<TorboxTorrentFileDto>
    ): DirectDebridResolveResult {
        val file = fileSelector.selectFile(files, request.resolve, request.season, request.episode)
            ?: return DirectDebridResolveResult.Stale
        val fileId = file.id ?: return DirectDebridResolveResult.Stale
        val link = requestLink(request, torrentId, fileId)
        if (link.isStale()) request.torrentKey?.let(index::remove)
        return link.toResult(file.displayName(), file.size)
    }

    private fun indexedFile(request: TorboxRequest): KnownFile? {
        val entry = request.torrentKey?.let(index::get) ?: return null
        val file = fileSelector.selectFile(entry.files, request.resolve, request.season, request.episode)
            ?: return null
        return KnownFile(
            torrentId = entry.torrentId,
            fileId = file.id ?: return null,
            filename = file.displayName(),
            size = file.size
        )
    }

    private suspend fun requestLink(request: TorboxRequest, torrentId: Int, fileId: Int): LinkAnswer {
        val response = retryTorboxRateLimit {
            api.requestDownloadLink(
                authorization = request.authorization,
                token = request.apiKey,
                torrentId = torrentId,
                fileId = fileId,
                zipLink = false,
                redirect = false,
                appendName = false
            )
        }
        val url = if (response.isSuccessful) response.body()?.data?.takeIf { it.isNotBlank() } else null
        return if (url != null) {
            LinkAnswer.Link(url)
        } else {
            LinkAnswer.Failed(response.failureKind("requestDownloadLink"))
        }
    }

    /**
     * Fills the index from the account's torrent library, at most once every ten minutes. A failure
     * only means the cold path runs, so it is not reported.
     */
    private suspend fun syncLibrary(apiKey: String) {
        val library = library(apiKey)
        library.mutex.withLock {
            val now = nowMs()
            val previousAttempt = library.attemptedAtMs
            if (previousAttempt != null && now - previousAttempt < TORBOX_LIBRARY_SYNC_INTERVAL_MS) return
            library.attemptedAtMs = now
            try {
                val response = retryTorboxRateLimit {
                    api.listTorrents(authorization = "Bearer $apiKey", bypassCache = false)
                }
                val body = response.body()
                val torrents = body?.data
                if (!response.isSuccessful || body?.success == false || torrents == null) return
                torrents.forEach { torrent ->
                    val torrentId = torrent.id ?: return@forEach
                    library.torrentIds += torrentId
                    torboxTorrentKey(apiKey, torrent.hash)?.let { key ->
                        index.putTorrent(key, torrentId, torrent.files.orEmpty())
                    }
                }
                library.completeListingAtMs = now.takeIf { torrents.size < TORBOX_LIBRARY_PAGE_SIZE }
            } catch (error: CancellationException) {
                library.attemptedAtMs = previousAttempt
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "library listing failed with ${error::class.simpleName}")
            }
        }
    }

    private fun library(apiKey: String): Library =
        libraries.getOrPut(torboxAccountFingerprint(apiKey)) { Library() }

    /**
     * Schedules the deletion of a torrent that a speculative resolve added. Anything that may have
     * been in the library already is left alone: an id seen before, or no recent complete listing to
     * tell by.
     */
    private fun trackCreatedTorrent(request: TorboxRequest, torrentId: Int, hadTorrent: Boolean) {
        val library = library(request.apiKey)
        val cleanup = request.speculative
        if (cleanup == null) {
            library.torrentIds += torrentId
            return
        }
        val key = request.torrentKey ?: return
        val listedAt = library.completeListingAtMs ?: return
        if (hadTorrent || nowMs() - listedAt >= TORBOX_LIBRARY_SYNC_INTERVAL_MS) return
        if (torrentId in library.torrentIds) return
        synchronized(speculativeLock) {
            if (key in playedTorrents || key in speculativeAdds) return
            val job = cleanup.scope.launch(start = CoroutineStart.LAZY) {
                delay(TORBOX_SPECULATIVE_ADD_TTL_MS)
                deleteUnplayedAdd(key, torrentId, request.authorization, cleanup)
            }
            speculativeAdds[key] = SpeculativeAdd(job)
            job.start()
        }
    }

    private suspend fun deleteUnplayedAdd(
        torrentKey: String,
        torrentId: Int,
        authorization: String,
        cleanup: TorboxSpeculativeCleanup
    ) {
        synchronized(speculativeLock) {
            val add = speculativeAdds[torrentKey] ?: return
            add.deleting = true
        }
        try {
            index.remove(torrentKey)
            val response = retryTorboxRateLimit {
                api.controlTorrent(authorization, TorboxControlTorrentRequestDto(torrentId, "delete"))
            }
            if (!response.isSuccessful) Log.w(TAG, "speculative cleanup failed: http=${response.code()}")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "speculative cleanup failed with ${error::class.simpleName}")
        } finally {
            withContext(NonCancellable) { cleanup.onDeleted(torrentKey) }
            synchronized(speculativeLock) { speculativeAdds.remove(torrentKey) }
        }
    }

    private fun Response<TorboxEnvelopeDto<TorboxCreateTorrentDataDto>>.extractTorrentId(): Int? {
        if (!isSuccessful) return null
        val body = body()
        if (body?.success == false) return null
        return body?.data?.resolvedTorrentId()
    }

    private fun buildMagnetUri(resolve: StreamClientResolve): String? {
        val hash = resolve.infoHash?.takeIf { it.isNotBlank() } ?: return null
        return buildString {
            append("magnet:?xt=urn:btih:")
            append(hash)
            resolve.sources
                ?.filter { it.isNotBlank() }
                ?.forEach { source ->
                    append("&tr=")
                    append(java.net.URLEncoder.encode(source, "UTF-8"))
                }
        }
    }

    private fun String.toTextPart(): RequestBody {
        return toRequestBody("text/plain".toMediaType())
    }

    private class TorboxRequest(
        val apiKey: String,
        val magnet: String,
        val torrentKey: String?,
        val resolve: StreamClientResolve,
        val season: Int?,
        val episode: Int?,
        val speculative: TorboxSpeculativeCleanup?
    ) {
        val authorization = "Bearer $apiKey"
    }

    /** A file whose id is known; [torrentId] is null when only `checkcached` has listed it. */
    private class KnownFile(
        val torrentId: Int?,
        val fileId: Int,
        val filename: String?,
        val size: Long?
    )

    private fun DirectDebridIdentity.knownFile(): KnownFile? = KnownFile(
        torrentId = torrentId?.toIntId() ?: return null,
        fileId = fileId?.toIntId() ?: return null,
        filename = filename,
        size = null
    )

    private fun Long.toIntId(): Int? = takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()

    private sealed class LinkAnswer {
        class Link(val url: String) : LinkAnswer()
        class Failed(val kind: TorboxFailureKind) : LinkAnswer()

        /** TorBox no longer knows the torrent or file that was asked for. */
        fun isStale(): Boolean = this is Failed && kind == TorboxFailureKind.STALE

        fun toResult(filename: String?, size: Long?): DirectDebridResolveResult = when (this) {
            is Link -> DirectDebridResolveResult.Success(
                url = url,
                filename = filename?.takeIf { it.isNotBlank() },
                videoSize = size
            )
            is Failed -> kind.toResult()
        }
    }

    private class Library {
        val mutex = Mutex()
        @Volatile var attemptedAtMs: Long? = null
        @Volatile var completeListingAtMs: Long? = null
        /** Every torrent id seen in a listing or added for playback; none of these is ever deleted. */
        val torrentIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    }

    private class SpeculativeAdd(val job: Job) {
        var deleting = false
    }
}

/** Runs [call], and once more after the wait TorBox asks for when it answers 429 with a short one. */
internal suspend fun <T> retryTorboxRateLimit(call: suspend () -> Response<T>): Response<T> {
    val response = call()
    if (response.code() != 429) return response
    val seconds = response.headers()["Retry-After"]?.trim()?.toLongOrNull() ?: return response
    if (seconds !in 0..TORBOX_MAX_RETRY_AFTER_SECONDS) return response
    delay(seconds * 1000)
    return call()
}

/** How a TorBox API response that did not yield a usable link should be read. */
internal enum class TorboxFailureKind {
    /** Credentials rejected. Says nothing about the torrent or the delivery link. */
    UNAUTHORIZED,
    RATE_LIMITED,
    /** The torrent is not cached and the request was limited to cached torrents. */
    NOT_CACHED,
    /** The torrent or file is no longer usable; a fresh stream search may find another. */
    STALE,
    /** A server-side failure we cannot attribute to the torrent, the key, or the limits. */
    UNKNOWN
}

/**
 * Classifies a failed TorBox response from its HTTP status and the envelope's error/detail text.
 * Text is read for every status, so a cached-only refusal is recognised whatever status it arrives
 * with; the status alone decides only when the text is silent.
 */
internal fun torboxFailureKind(httpCode: Int, envelopeText: String): TorboxFailureKind {
    val text = envelopeText.lowercase()
    return when {
        httpCode == 401 || httpCode == 403 || text.containsAny(TORBOX_AUTH_MARKERS) -> TorboxFailureKind.UNAUTHORIZED
        httpCode == 429 || text.containsAny(TORBOX_RATE_LIMIT_MARKERS) -> TorboxFailureKind.RATE_LIMITED
        httpCode == 409 || text.containsAny(TORBOX_NOT_CACHED_MARKERS) -> TorboxFailureKind.NOT_CACHED
        text.containsAny(TORBOX_NOT_FOUND_MARKERS) -> TorboxFailureKind.STALE
        httpCode in 500..599 -> TorboxFailureKind.UNKNOWN
        else -> TorboxFailureKind.STALE
    }
}

private fun TorboxFailureKind.toResult(): DirectDebridResolveResult = when (this) {
    TorboxFailureKind.NOT_CACHED -> DirectDebridResolveResult.NotCached
    TorboxFailureKind.STALE -> DirectDebridResolveResult.Stale
    TorboxFailureKind.UNAUTHORIZED,
    TorboxFailureKind.RATE_LIMITED,
    TorboxFailureKind.UNKNOWN -> DirectDebridResolveResult.Error
}

private fun <T> Response<TorboxEnvelopeDto<T>>.toFailureResult(operation: String): DirectDebridResolveResult =
    failureKind(operation).toResult()

/** Reads an error body, so it can be asked once per response. */
private fun <T> Response<TorboxEnvelopeDto<T>>.failureKind(operation: String): TorboxFailureKind {
    val kind = torboxFailureKind(httpCode = code(), envelopeText = envelopeFailureText())
    Log.w(TAG, "$operation did not return a link: kind=$kind http=${code()}")
    return kind
}

/**
 * The envelope's error and detail text. A success body is read through the typed envelope; an error
 * body is read from its raw JSON, because Retrofit leaves [Response.body] empty for error statuses.
 */
private fun <T> Response<TorboxEnvelopeDto<T>>.envelopeFailureText(): String {
    body()?.let { envelope ->
        return listOfNotNull(envelope.error, envelope.detail).joinToString(" ")
    }
    val raw = runCatching { errorBody()?.use { it.string() } }.getOrNull()
        .orEmpty()
        .take(MAX_ENVELOPE_TEXT_CHARS)
    return TORBOX_ENVELOPE_TEXT_FIELD.findAll(raw).joinToString(" ") { match -> match.groupValues[2] }
}

private val TORBOX_ENVELOPE_TEXT_FIELD = Regex("\"(error|detail)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.){0,512})\"")

private val TORBOX_AUTH_MARKERS = listOf(
    "unauthorized",
    "unauthenticated",
    "not authenticated",
    "authentication",
    "auth_error",
    "invalid token",
    "invalid_token",
    "api key",
    "api_key",
    "forbidden"
)

private val TORBOX_RATE_LIMIT_MARKERS = listOf(
    "rate limit",
    "rate_limit",
    "ratelimit",
    "too many requests"
)

/** An unknown or invalid id, whatever status it arrives with. */
private val TORBOX_NOT_FOUND_MARKERS = listOf(
    "not found",
    "not_found",
    "invalid id",
    "invalid_id",
    "invalid torrent",
    "invalid_torrent",
    "invalid file",
    "invalid_file",
    "does not exist"
)

private val TORBOX_NOT_CACHED_MARKERS = listOf(
    "not cached",
    "not_cached",
    "notcached",
    "uncached",
    "not in cache",
    "not_in_cache",
    "only_if_cached",
    "only if cached",
    "cached only",
    "cached_only"
)

private fun String.containsAny(markers: List<String>): Boolean = markers.any { contains(it) }

sealed class DirectDebridResolveResult {
    data class Success(
        val url: String,
        val filename: String?,
        val videoSize: Long?
    ) : DirectDebridResolveResult()

    data object MissingApiKey : DirectDebridResolveResult()
    data object NotCached : DirectDebridResolveResult()
    data object Stale : DirectDebridResolveResult()
    data object Error : DirectDebridResolveResult()
}
