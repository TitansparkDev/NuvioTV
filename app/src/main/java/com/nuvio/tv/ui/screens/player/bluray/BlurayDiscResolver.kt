// Adapted from NuvioMobile-Enhanced (GPL-3.0), composeApp/src/androidMain/kotlin/com/nuvio/app/features/player/bluray/BlurayDiscResolver.kt
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player.bluray

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.nuvio.tv.ui.screens.player.BlurayClipInfo
import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver
import com.nuvio.tv.ui.screens.player.BlurayPlaylistResolver.ParsedMpls

internal data class BlurayTitle(
    val name: String,
    val clipUris: List<String>,
    val durationsMs: List<Long>,
) {
    val durationMs: Long get() = durationsMs.sum()
}

internal class BlurayDisc(
    val titles: List<BlurayTitle>,
    val featureIndex: Int,
    val bdavUris: Set<String> = emptySet(),
) {
    val feature: BlurayTitle get() = titles[featureIndex]

    fun isBdavUri(uri: Uri): Boolean {
        val value = uri.toString()
        return value in bdavUris || BlurayPlaylistResolver.isLikelyBdavM2tsUrl(value)
    }
}

internal object BlurayDiscResolver {
    private const val TAG = "BlurayDiscResolver"
    private const val PROBE_BYTES = 256 * 1024
    private const val LISTING_BYTES = 512 * 1024
    private const val MPLS_BYTES = 1024 * 1024
    private const val MAX_PLAYLISTS = 1000
    private const val PLAYLIST_THREADS = 8
    private val CLIP_PATH = Regex("(?i)/BDMV/(STREAM)/(\\d{5})\\.(m2ts)$")
    private val CLIP_NAME = Regex("(?i)^(\\d{5})\\.m2ts$")
    private val BDMV_FILE_PATH = Regex("(?i)/(BDMV)/(index\\.bdmv|movieobject\\.bdmv)$")
    private val MPLS_PATH = Regex("(?i)/(BDMV)/(PLAYLIST)/\\d{5}\\.mpls$")
    private val CANDIDATE_PLAYLISTS = ((0..19) + (800..819) + (1..9).map { it * 100 }).distinct()

    fun isDiscEntryUrl(url: String): Boolean {
        val path = extractPath(url)
        return BDMV_FILE_PATH.containsMatchIn(path) || MPLS_PATH.containsMatchIn(path)
    }

    fun singleClipDisc(url: String): BlurayDisc = singleClip(url)

    fun isCandidate(url: String): Boolean =
        BlurayIsoImage.isLikelyIsoUrl(url) || BlurayPlaylistResolver.isLikelyBdavM2tsUrl(url) || looksLikeBlurayPath(url)

    fun resolveBeforePlayback(url: String, metadataFactory: DataSource.Factory): BlurayDisc? {
        if (BlurayIsoImage.isLikelyIsoUrl(url)) {
            fromIso(url, metadataFactory)?.let { return it }
        }
        if (isHttp(url)) {
            val path = extractPath(url)
            when {
                CLIP_PATH.containsMatchIn(path) -> probeHttpClipFolder(url, metadataFactory)
                BDMV_FILE_PATH.containsMatchIn(path) -> probeHttpBdmvFile(url, metadataFactory)
                MPLS_PATH.containsMatchIn(path) -> probeHttpPlaylistFile(url, metadataFactory)
                else -> null
            }?.let { return it }
        }
        if (BlurayPlaylistResolver.isLikelyBdavM2tsUrl(url)) return singleClip(url)
        return null
    }

    fun probeAfterFailure(url: String, metadataFactory: DataSource.Factory): BlurayDisc? {
        val head = readBytes(metadataFactory, Uri.parse(url), PROBE_BYTES) ?: return null
        if (BlurayIsoImage.looksLikeUdfImage(head)) return fromIso(url, metadataFactory)
        if (BlurayPlaylistResolver.isBdavPacketPattern(head)) return singleClip(url, explicitBdav = true)
        if (isHttp(url) && BlurayPlaylistResolver.looksLikeBlurayDirectoryHtml(String(head, Charsets.UTF_8))) {
            return probeHttpDirectory(url, metadataFactory)
        }
        return null
    }

    fun titleLanguages(title: BlurayTitle, metadataFactory: DataSource.Factory): Pair<List<String>, List<String>> {
        val empty = emptyList<String>() to emptyList<String>()
        val clip = title.clipUris.firstOrNull()?.let(Uri::parse) ?: return empty
        val infoPath = BlurayClipInfo.clipInfoPath(clip.path.orEmpty()) ?: return empty
        val bytes = readBytes(BlurayIsoDataSourceFactory(metadataFactory), clip.buildUpon().path(infoPath).build(), MPLS_BYTES)
            ?: return empty
        val languages = BlurayClipInfo.parseLanguages(bytes)
        fun among(vararg pids: IntRange) =
            languages.filterKeys { pid -> pids.any { pid in it } }.toSortedMap().values.distinct()
        return among(0x1100..0x111F) to among(0x1200..0x12FF, 0x1800..0x181F)
    }

    private fun singleClip(url: String, explicitBdav: Boolean = false): BlurayDisc =
        BlurayDisc(
            titles = listOf(BlurayTitle(name = clipName(url), clipUris = listOf(url), durationsMs = listOf(0L))),
            featureIndex = 0,
            bdavUris = if (explicitBdav) setOf(url) else emptySet(),
        )

    private fun clipName(url: String): String =
        extractPath(url).substringAfterLast('/').ifBlank { url }

    fun fromIso(url: String, metadataFactory: DataSource.Factory): BlurayDisc? {
        val image = BlurayIsoImage.open(Uri.parse(url), metadataFactory) ?: return null
        try {
            val clips = image.list("BDMV/STREAM")
                .mapNotNull { name -> CLIP_NAME.find(name)?.groupValues?.get(1)?.let { it to name } }
                .toMap()
            val names = image.list("BDMV/PLAYLIST")
                .filter { it.endsWith(".mpls", ignoreCase = true) }
                .sorted()
                .take(MAX_PLAYLISTS)
            val playlists = parallel(names) { name ->
                image.readFile("BDMV/PLAYLIST/$name", MPLS_BYTES)?.let { BlurayPlaylistResolver.parseMpls(name, it) }
            }
            return buildDisc(playlists, currentClipId = null) { clipId ->
                clips[clipId]?.let { image.clipUri("BDMV/STREAM/$it") }
            }
        } finally {
            image.releaseReadCache()
        }
    }

    private class HttpBdmv(private val bdmv: HttpUrl, val upper: Boolean, private val query: String?) {
        fun child(path: String): HttpUrl? =
            bdmv.resolve(path)?.let { url -> if (query == null) url else url.newBuilder().encodedQuery(query).build() }

        val playlistDir: HttpUrl? get() = child(if (upper) "PLAYLIST/" else "playlist/")

        fun playlist(name: String): HttpUrl? = child((if (upper) "PLAYLIST/" else "playlist/") + name)

        fun clip(id: String, extension: String = "m2ts"): HttpUrl? = child((if (upper) "STREAM/" else "stream/") + "$id.$extension")

        val movieObjects: List<HttpUrl>
            get() = listOf("MovieObject.bdmv", "MOVIEOBJECT.BDMV", "movieobject.bdmv").mapNotNull(::child)
    }

    private fun probeHttpClipFolder(url: String, metadataFactory: DataSource.Factory): BlurayDisc? {
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        val match = CLIP_PATH.find(httpUrl.encodedPath) ?: return null
        val (stream, clipId, extension) = match.destructured
        val bdmv = HttpBdmv(httpUrl.resolve("../") ?: return null, stream != stream.lowercase(Locale.US), httpUrl.encodedQuery)
        val playlists = fetchHttpPlaylists(bdmv, metadataFactory)
        if (playlists.isEmpty()) return null
        return buildDisc(playlists, currentClipId = clipId, currentClipUri = url) { id ->
            if (id == clipId) url else bdmv.clip(id, extension)?.toString()
        }
    }

    private fun probeHttpBdmvFile(url: String, metadataFactory: DataSource.Factory): BlurayDisc? {
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        val match = BDMV_FILE_PATH.find(httpUrl.encodedPath) ?: return null
        val folder = match.groupValues[1]
        val bdmv = HttpBdmv(httpUrl.resolve("./") ?: return null, folder != folder.lowercase(Locale.US), httpUrl.encodedQuery)
        val playlists = fetchHttpPlaylists(bdmv, metadataFactory)
        if (playlists.isEmpty()) {
            Log.w(TAG, "no playlists found beside ${httpUrl.encodedPath}")
            return null
        }
        return buildDisc(playlists, currentClipId = null) { id -> bdmv.clip(id)?.toString() }
    }

    private fun probeHttpPlaylistFile(url: String, metadataFactory: DataSource.Factory): BlurayDisc? {
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        val match = MPLS_PATH.find(httpUrl.encodedPath) ?: return null
        val folder = match.groupValues[2]
        val name = httpUrl.pathSegments.lastOrNull().orEmpty()
        val bdmv = HttpBdmv(httpUrl.resolve("../") ?: return null, folder != folder.lowercase(Locale.US), httpUrl.encodedQuery)
        val selected = readBytes(metadataFactory, Uri.parse(url), MPLS_BYTES)?.let { BlurayPlaylistResolver.parseMpls(name, it) } ?: return null
        val others = fetchHttpPlaylists(bdmv, metadataFactory, probeCandidates = false)
            .filterNot { it.name.equals(name, ignoreCase = true) }
        return buildDisc(listOf(selected) + others, currentClipId = null, preferredFeature = name) { id ->
            bdmv.clip(id)?.toString()
        }
    }

    private fun probeHttpDirectory(url: String, metadataFactory: DataSource.Factory): BlurayDisc? {
        val httpUrl = url.toHttpUrlOrNull() ?: return null
        val rootUrl = if (httpUrl.encodedPath.endsWith("/")) httpUrl else httpUrl.newBuilder().addPathSegment("").build()
        val bdmv = HttpBdmv(rootUrl.resolve("BDMV/") ?: return null, upper = true, query = httpUrl.encodedQuery)
        val playlists = fetchHttpPlaylists(bdmv, metadataFactory)
        if (playlists.isEmpty()) {
            Log.w(TAG, "HTTP Blu-ray folder has no .mpls at ${bdmv.playlistDir?.encodedPath}")
            return null
        }
        return buildDisc(playlists, currentClipId = null) { id -> bdmv.clip(id)?.toString() }
    }

    private fun fetchHttpPlaylists(
        bdmv: HttpBdmv,
        metadataFactory: DataSource.Factory,
        probeCandidates: Boolean = true,
    ): List<ParsedMpls> {
        val listed = bdmv.playlistDir
            ?.let { readBytes(metadataFactory, Uri.parse(it.toString()), LISTING_BYTES, quiet = true) }
            ?.let { BlurayPlaylistResolver.extractPlaylistNames(String(it, Charsets.UTF_8)) }
            .orEmpty()
        fetchPlaylistNames(bdmv, listed.take(MAX_PLAYLISTS), metadataFactory).takeIf { it.isNotEmpty() }?.let { return it }
        val fromMovieObjects = bdmv.movieObjects.firstNotNullOfOrNull { url ->
            readBytes(metadataFactory, Uri.parse(url.toString()), MPLS_BYTES, quiet = true)
                ?.let(::parseMovieObjectPlaylists)
                ?.takeIf { it.isNotEmpty() }
        }.orEmpty()
        if (fromMovieObjects.isNotEmpty()) {
            Log.i(TAG, "playlists from movie objects: ${fromMovieObjects.size}")
            fetchPlaylistNames(bdmv, fromMovieObjects.map(::playlistName), metadataFactory)
                .takeIf { it.isNotEmpty() }
                ?.let { return it }
        }
        if (!probeCandidates) return emptyList()
        return fetchPlaylistNames(bdmv, CANDIDATE_PLAYLISTS.map(::playlistName), metadataFactory)
    }

    private fun fetchPlaylistNames(bdmv: HttpBdmv, names: List<String>, metadataFactory: DataSource.Factory): List<ParsedMpls> {
        if (names.isEmpty()) return emptyList()
        return parallel(names) { name ->
            bdmv.playlist(name)
                ?.let { readBytes(metadataFactory, Uri.parse(it.toString()), MPLS_BYTES, quiet = true) }
                ?.let { BlurayPlaylistResolver.parseMpls(name, it) }
        }
    }

    private fun playlistName(number: Int): String = "%05d.mpls".format(Locale.US, number)

    fun parseMovieObjectPlaylists(data: ByteArray): List<Int> {
        if (data.size < 46 || readAscii(data, 0, 4) != "MOBJ") return emptyList()
        val objectCount = readUInt16(data, 48)
        var cursor = 50
        val out = LinkedHashSet<Int>()
        repeat(objectCount) {
            if (cursor + 4 > data.size) return out.toList()
            val commandCount = readUInt16(data, cursor + 2)
            cursor += 4
            repeat(commandCount) {
                if (cursor + 12 > data.size) return out.toList()
                val head = data[cursor].toInt() and 0xFF
                val options = data[cursor + 1].toInt() and 0xFF
                val operands = head ushr 5
                val group = (head ushr 3) and 0x3
                val subGroup = head and 0x7
                val immediate = options and 0x80 != 0
                val branch = options and 0x0F
                if (operands >= 1 && group == 0 && subGroup == 2 && immediate && branch <= 2) {
                    val playlist = readUInt32(data, cursor + 4)
                    if (playlist in 0..99_999) out += playlist.toInt()
                }
                cursor += 12
            }
        }
        return out.toList()
    }

    private fun buildDisc(
        playlists: List<ParsedMpls>,
        currentClipId: String?,
        currentClipUri: String? = null,
        preferredFeature: String? = null,
        clipUri: (String) -> String?,
    ): BlurayDisc? {
        fun toTitle(playlist: ParsedMpls): BlurayTitle? {
            val clips = playlist.clipIds.withIndex().mapNotNull { (index, id) ->
                clipUri(id)?.let { it to playlist.itemDurationMs(index) }
            }
            if (clips.isEmpty()) return null
            return BlurayTitle(playlist.name, clips.map { it.first }, clips.map { it.second })
        }
        val main = playlists.firstOrNull { it.name.equals(preferredFeature, ignoreCase = true) }
            ?: BlurayPlaylistResolver.selectMainPlaylist(if (currentClipId != null) playlists.filter { currentClipId in it.clipIds } else playlists)
        val mainTitle = main?.let(::toTitle)
        if (mainTitle == null) {
            return currentClipUri?.let { singleClip(it) }
        }
        val titles = BlurayPlaylistResolver.selectTitles(playlists).mapNotNull(::toTitle).toMutableList()
        var featureIndex = titles.indexOfFirst { it.name == mainTitle.name }
        if (featureIndex < 0) featureIndex = titles.indexOfFirst { it.clipUris == mainTitle.clipUris }
        if (featureIndex < 0) {
            titles.add(0, mainTitle)
            featureIndex = 0
        }
        Log.i(TAG, "Blu-ray feature ${titles[featureIndex].name}: ${titles[featureIndex].clipUris.size} clips, ${titles.size} titles")
        return BlurayDisc(titles = titles, featureIndex = featureIndex)
    }

    private fun <T : Any> parallel(names: List<String>, block: (String) -> T?): List<T> {
        val pool = Executors.newFixedThreadPool(PLAYLIST_THREADS)
        return try {
            names.map { name -> pool.submit(Callable { runCatching { block(name) }.getOrNull() }) }
                .mapNotNull { future ->
                    try {
                        future.get(30, TimeUnit.SECONDS)
                    } catch (_: ExecutionException) {
                        null
                    } catch (_: TimeoutException) {
                        null
                    }
                }
        } finally {
            pool.shutdownNow()
        }
    }

    fun readBytes(factory: DataSource.Factory, uri: Uri, maxBytes: Int, quiet: Boolean = false): ByteArray? {
        val source = factory.createDataSource()
        return try {
            source.open(DataSpec.Builder().setUri(uri).setLength(maxBytes.toLong()).build())
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 shl 10)
            while (out.size() < maxBytes) {
                val read = source.read(buffer, 0, minOf(buffer.size, maxBytes - out.size()))
                if (read == C.RESULT_END_OF_INPUT) break
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        } catch (error: Exception) {
            if (!quiet) Log.w(TAG, "read failed for ${uri.lastPathSegment}: ${error.javaClass.simpleName}: ${error.message}")
            null
        } finally {
            runCatching { source.close() }
        }
    }

    private fun isHttp(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun readUInt16(data: ByteArray, offset: Int): Int {
        if (offset + 1 >= data.size) return 0
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    private fun readUInt32(data: ByteArray, offset: Int): Long {
        if (offset + 3 >= data.size) return 0L
        return ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
    }

    private fun readAscii(data: ByteArray, offset: Int, length: Int): String {
        if (offset < 0 || length <= 0 || offset + length > data.size) return ""
        return String(data, offset, length, StandardCharsets.US_ASCII).trim()
    }

    private fun extractPath(url: String): String =
        url.substringBefore('#').substringBefore('?').substringAfter("://").let { rest ->
            if ('/' in rest) rest.substring(rest.indexOf('/')) else rest
        }

    private fun looksLikeBlurayPath(url: String): Boolean {
        val path = extractPath(url).lowercase(Locale.US)
        return path.contains("/bdmv") || path.endsWith(".mpls") || path.endsWith("index.bdmv")
    }
}
