// Adapted from NuvioMobile-Enhanced (GPL-3.0), composeApp/src/androidMain/kotlin/com/nuvio/app/features/player/PlayerChapterReader.kt
package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.ui.screens.player.MatroskaChapterLoader.ChapterLoadOutcome
import com.nuvio.tv.ui.screens.player.MatroskaChapterLoader.RangeFetchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Reads the chapters of an MP4/MOV/M4V file over HTTP range requests, for ExoPlayer, which does
 * not list them (mpv does).
 *
 * It walks the box headers to `moov`, which may follow the media data, and reads the Nero chapter
 * list (`udta/chpl`) or else the QuickTime chapter text track, without downloading the rest of
 * `moov`. Best-effort: anything unexpected gives no chapters.
 */
internal object Mp4ChapterLoader {
    private const val TAG = "Mp4ChapterLoader"
    private const val TOTAL_TIMEOUT_MS = 12_000L
    private val DEFAULT_RETRY_DELAYS_MS = listOf(1_500L, 3_000L)

    suspend fun load(url: String, headers: Map<String, String>): List<PlayerChapter> {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return emptyList()
        }
        return withContext(Dispatchers.IO) {
            loadWithFetcher(url, headers) { requestUrl, requestHeaders, start, length ->
                MatroskaChapterLoader.fetchRange(requestUrl, requestHeaders, start, length)
            }
        }
    }

    internal suspend fun loadWithFetcher(
        url: String,
        headers: Map<String, String>,
        retryDelaysMs: List<Long> = DEFAULT_RETRY_DELAYS_MS,
        attemptTimeoutMs: Long = TOTAL_TIMEOUT_MS,
        fetchRange: suspend (url: String, headers: Map<String, String>, start: Long, length: Int) -> RangeFetchResult
    ): List<PlayerChapter> {
        val totalAttempts = retryDelaysMs.size + 1
        for (attempt in 0 until totalAttempts) {
            val outcome = try {
                withTimeoutOrNull(attemptTimeoutMs) {
                    Mp4ChapterParser(Mp4RangeReader(url, headers, fetchRange)).readChapters()
                } ?: ChapterLoadOutcome.TransientFailure("timeout")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Mp4RangeFetchException) {
                e.outcome
            } catch (e: IOException) {
                ChapterLoadOutcome.TransientFailure("io:${e.javaClass.simpleName}")
            } catch (e: Exception) {
                // Range fetches report their failures as results, so what is thrown here comes from
                // parsing the file or building the request: retrying would fail the same way.
                ChapterLoadOutcome.PermanentFailure("exception:${e.javaClass.simpleName}")
            }

            when (outcome) {
                is ChapterLoadOutcome.Loaded -> return outcome.chapters
                ChapterLoadOutcome.NoChapters -> return emptyList()
                is ChapterLoadOutcome.PermanentFailure -> {
                    Log.w(TAG, "Chapter load aborted permanently (${outcome.reason})")
                    return emptyList()
                }
                is ChapterLoadOutcome.TransientFailure -> {
                    Log.w(TAG, "Chapter load attempt ${attempt + 1}/$totalAttempts failed (${outcome.reason})")
                    if (attempt < retryDelaysMs.size) {
                        delay(retryDelaysMs[attempt])
                    } else {
                        return emptyList()
                    }
                }
            }
        }
        return emptyList()
    }
}

/** A failed range request, carried out of the box walk to the retry loop. */
private class Mp4RangeFetchException(val outcome: ChapterLoadOutcome) : Exception()

/** Reads bytes of the remote file, keeping each fetched window so nearby boxes cost no request. */
private class Mp4RangeReader(
    private val url: String,
    private val headers: Map<String, String>,
    private val fetchRange: suspend (url: String, headers: Map<String, String>, start: Long, length: Int) -> RangeFetchResult
) {
    private class Window(val start: Long, val bytes: ByteArray)

    private val windows = mutableListOf<Window>()
    private var followUpUrl = url
    private var requests = 0

    /** [length] bytes at [position], or null when the file ends before then or too many requests were made. */
    suspend fun read(position: Long, length: Int, fetchLength: Int = WINDOW_BYTES): ByteArray? {
        if (position < 0L || length < 0 || position > Long.MAX_VALUE - maxOf(length, fetchLength)) return null
        val cached = windows.firstOrNull { position >= it.start && position + length <= it.start + it.bytes.size }
        if (cached != null) {
            val offset = (position - cached.start).toInt()
            return cached.bytes.copyOfRange(offset, offset + length)
        }
        if (requests >= MAX_REQUESTS) return null
        requests++
        val bytes = when (val fetched = fetchRange(followUpUrl, headers, position, maxOf(length, fetchLength))) {
            is RangeFetchResult.Success -> {
                if (requests == 1) {
                    followUpUrl = MatroskaChapterLoader.followUpRangeUrl(url, fetched.resolvedUrl, headers)
                }
                fetched.bytes
            }
            is RangeFetchResult.PermanentFailure ->
                throw Mp4RangeFetchException(ChapterLoadOutcome.PermanentFailure(fetched.reason))
            is RangeFetchResult.TransientFailure ->
                throw Mp4RangeFetchException(ChapterLoadOutcome.TransientFailure(fetched.reason))
        }
        windows += Window(position, bytes)
        return if (bytes.size < length) null else bytes.copyOfRange(0, length)
    }

    private companion object {
        const val WINDOW_BYTES = 64 * 1024
        const val MAX_REQUESTS = 48
    }
}

/** MP4 box walking and chapter parsing; all I/O goes through [reader]. */
private class Mp4ChapterParser(private val reader: Mp4RangeReader) {
    private class Box(val type: String, val bodyStart: Long, val end: Long) {
        val bodySize: Long get() = end - bodyStart
    }

    private class Track(val id: Long?, val chapterTrackIds: List<Long>, val mdia: Box?)

    private class Sample(val offset: Long, val size: Long, val startMs: Long)

    suspend fun readChapters(): ChapterLoadOutcome {
        val moov = findMoov() ?: return ChapterLoadOutcome.NoChapters
        val moovChildren = children(moov)
        val chapters = readChapterList(moovChildren).ifEmpty { readChapterTrack(moovChildren) }
        return if (chapters.isEmpty()) ChapterLoadOutcome.NoChapters else ChapterLoadOutcome.Loaded(chapters)
    }

    private suspend fun findMoov(): Box? {
        var position = 0L
        for (index in 0 until MAX_BOXES) {
            val box = boxAt(position) ?: return null
            if (index == 0 && box.type !in FIRST_BOX_TYPES) return null
            if (box.type == "moov") return box
            position = box.end
        }
        return null
    }

    /** The box starting at [position]. Null past the end, or for a size of 0 ("to the end of file"). */
    private suspend fun boxAt(position: Long): Box? {
        val header = reader.read(position, HEADER_BYTES) ?: return null
        var size = uint32(header, 0)
        var headerSize = HEADER_BYTES
        if (size == 1L) {
            val large = reader.read(position, LARGE_HEADER_BYTES) ?: return null
            size = int64(large, HEADER_BYTES)
            headerSize = LARGE_HEADER_BYTES
        }
        if (size < headerSize || size > Long.MAX_VALUE - position) return null
        val type = String(header, 4, 4, Charsets.ISO_8859_1)
        return Box(type, position + headerSize, position + size)
    }

    private suspend fun children(parent: Box): List<Box> {
        val result = mutableListOf<Box>()
        var position = parent.bodyStart
        while (position <= parent.end - HEADER_BYTES && result.size < MAX_BOXES) {
            val child = boxAt(position) ?: break
            if (child.end > parent.end) break
            result += child
            position = child.end
        }
        return result
    }

    private suspend fun child(parent: Box, type: String): Box? = children(parent).firstOrNull { it.type == type }

    private suspend fun body(box: Box, maxBytes: Int): ByteArray? {
        if (box.bodySize <= 0L || box.bodySize > maxBytes) return null
        return reader.read(box.bodyStart, box.bodySize.toInt())
    }

    private suspend fun readChapterList(moovChildren: List<Box>): List<PlayerChapter> {
        for (udta in moovChildren.filter { it.type == "udta" }) {
            val chpl = child(udta, "chpl") ?: continue
            val bytes = body(chpl, MAX_CHPL_BYTES) ?: continue
            return PlayerChapters.normalize(parseChpl(bytes))
        }
        return emptyList()
    }

    /** Version, flags, 4 more bytes from version 1, a count, then (start in 100 ns, length, UTF-8 title). */
    private fun parseChpl(chpl: ByteArray): List<PlayerChapter> {
        if (chpl.isEmpty()) return emptyList()
        val countAt = if (chpl[0].toInt() == 0) 4 else 8
        if (chpl.size <= countAt) return emptyList()
        val buffer = ByteBuffer.wrap(chpl, countAt, chpl.size - countAt)
        val count = buffer.get().toInt() and 0xFF
        return List(count) {
            if (buffer.remaining() < 9) return emptyList()
            val start = buffer.long
            val titleBytes = ByteArray(buffer.get().toInt() and 0xFF)
            if (buffer.remaining() < titleBytes.size) return emptyList()
            buffer.get(titleBytes)
            PlayerChapter(startMs = start / 10_000L, title = cleanTitle(String(titleBytes, Charsets.UTF_8)))
        }
    }

    /** The text track another track names as its chapters (`tref/chap`): one sample per chapter. */
    private suspend fun readChapterTrack(moovChildren: List<Box>): List<PlayerChapter> {
        val tracks = moovChildren.filter { it.type == "trak" }.map { readTrack(it) }
        val chapterTrackIds = tracks.flatMap { it.chapterTrackIds }.distinct()
        for (id in chapterTrackIds) {
            val mdia = tracks.firstOrNull { it.id == id }?.mdia ?: continue
            val samples = readTextSamples(mdia) ?: continue
            val chapters = samples.map { sample ->
                val title = readSampleTitle(sample) ?: return emptyList()
                PlayerChapter(startMs = sample.startMs, title = cleanTitle(title))
            }
            return PlayerChapters.normalize(chapters)
        }
        return emptyList()
    }

    private suspend fun readTrack(trak: Box): Track {
        val boxes = children(trak)
        val id = boxes.firstOrNull { it.type == "tkhd" }
            ?.let { body(it, MAX_TABLE_BYTES) }
            ?.let { versionedField(it) }
        val chapterTrackIds = boxes.firstOrNull { it.type == "tref" }
            ?.let { child(it, "chap") }
            ?.let { body(it, MAX_TABLE_BYTES) }
            ?.let { chap -> List(chap.size / 4) { uint32(chap, it * 4) } }
            .orEmpty()
        return Track(id, chapterTrackIds, boxes.firstOrNull { it.type == "mdia" })
    }

    /** The field after the two timestamps of `tkhd` (track id) and `mdhd` (timescale). */
    private fun versionedField(bytes: ByteArray): Long? {
        if (bytes.isEmpty()) return null
        val offset = if (bytes[0].toInt() == 1) 20 else 12
        return if (bytes.size >= offset + 4) uint32(bytes, offset) else null
    }

    /** Where each sample of a text track is and when it starts; null for any other kind of track. */
    private suspend fun readTextSamples(mdia: Box): List<Sample>? {
        val boxes = children(mdia)
        val handler = boxes.firstOrNull { it.type == "hdlr" }?.let { body(it, MAX_TABLE_BYTES) } ?: return null
        if (handler.size < 12 || String(handler, 8, 4, Charsets.ISO_8859_1) !in TEXT_HANDLERS) return null
        val timescale = boxes.firstOrNull { it.type == "mdhd" }
            ?.let { body(it, MAX_TABLE_BYTES) }
            ?.let { versionedField(it) }
            ?.takeIf { it > 0L }
            ?: return null
        val minf = boxes.firstOrNull { it.type == "minf" } ?: return null
        val stbl = child(minf, "stbl") ?: return null
        val tables = children(stbl)

        suspend fun table(type: String): ByteBuffer? = tables.firstOrNull { it.type == type }
            ?.let { body(it, MAX_TABLE_BYTES) }
            ?.takeIf { it.size >= 8 }
            ?.let { ByteBuffer.wrap(it, 4, it.size - 4) }

        val sizes = sampleSizes(table("stsz") ?: return null) ?: return null
        val starts = sampleStarts(table("stts") ?: return null, sizes.size) ?: return null
        val wideOffsets = tables.none { it.type == "stco" }
        val chunkOffsets = chunkOffsets(table(if (wideOffsets) "co64" else "stco") ?: return null, wideOffsets)
            ?: return null
        val offsets = sampleOffsets(table("stsc") ?: return null, chunkOffsets, sizes) ?: return null
        return sizes.indices.map { Sample(offsets[it], sizes[it], starts[it] * 1_000L / timescale) }
    }

    private fun sampleSizes(stsz: ByteBuffer): LongArray? {
        if (stsz.remaining() < 8) return null
        val uniformSize = stsz.uint32()
        val count = stsz.uint32()
        if (count !in 1L..MAX_TRACK_CHAPTERS.toLong()) return null
        if (uniformSize == 0L && stsz.remaining() < count * 4) return null
        return LongArray(count.toInt()) { if (uniformSize != 0L) uniformSize else stsz.uint32() }
    }

    private fun sampleStarts(stts: ByteBuffer, sampleCount: Int): LongArray? {
        val entries = stts.uint32()
        val starts = LongArray(sampleCount)
        var index = 0
        var time = 0L
        var entry = 0L
        while (entry < entries && index < sampleCount) {
            if (stts.remaining() < 8) return null
            var run = stts.uint32()
            val delta = stts.uint32()
            while (run > 0L && index < sampleCount) {
                starts[index++] = time
                time += delta
                run--
            }
            entry++
        }
        return if (index == sampleCount) starts else null
    }

    private fun chunkOffsets(table: ByteBuffer, wide: Boolean): LongArray? {
        val count = table.uint32()
        val entryBytes = if (wide) 8 else 4
        if (count > table.remaining() / entryBytes) return null
        return LongArray(count.toInt()) { if (wide) table.long else table.uint32() }
    }

    /** `stsc` runs: from a 1-based first chunk on, this many samples lie back to back in each chunk. */
    private fun sampleOffsets(stsc: ByteBuffer, chunkOffsets: LongArray, sizes: LongArray): LongArray? {
        val entries = stsc.uint32()
        if (entries > stsc.remaining() / 12) return null
        val runs = List(entries.toInt()) {
            val firstChunk = stsc.uint32()
            val samplesPerChunk = stsc.uint32()
            stsc.uint32() // sample description index
            firstChunk to samplesPerChunk
        }
        val offsets = LongArray(sizes.size)
        var index = 0
        for (chunk in chunkOffsets.indices) {
            var offset = chunkOffsets[chunk]
            var remaining = runs.lastOrNull { it.first <= chunk + 1 }?.second ?: return null
            while (remaining > 0L && index < sizes.size) {
                offsets[index] = offset
                offset += sizes[index]
                index++
                remaining--
            }
        }
        return if (index == sizes.size) offsets else null
    }

    /**
     * A text sample is a 16-bit length, that many bytes of UTF-8 (UTF-16 with a byte order mark),
     * then optional boxes such as `encd`. Null when it cannot be read.
     */
    private suspend fun readSampleTitle(sample: Sample): String? {
        if (sample.size < 2L) return null
        val length = minOf(sample.size, MAX_SAMPLE_BYTES.toLong()).toInt()
        val bytes = reader.read(sample.offset, length, SAMPLE_WINDOW_BYTES) ?: return null
        val textLength = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        if (textLength > sample.size - 2) return null
        val available = minOf(textLength, bytes.size - 2)
        val hasUtf16Mark = available >= 2 &&
            ((bytes[2] == 0xFE.toByte() && bytes[3] == 0xFF.toByte()) ||
                (bytes[2] == 0xFF.toByte() && bytes[3] == 0xFE.toByte()))
        return String(bytes, 2, available, if (hasUtf16Mark) Charsets.UTF_16 else Charsets.UTF_8)
    }

    private fun cleanTitle(title: String): String? = title.trimEnd('\u0000').trim().takeIf { it.isNotEmpty() }

    private fun ByteBuffer.uint32(): Long = int.toLong() and 0xFFFFFFFFL

    private fun uint32(bytes: ByteArray, at: Int): Long = ByteBuffer.wrap(bytes, at, 4).uint32()

    private fun int64(bytes: ByteArray, at: Int): Long = ByteBuffer.wrap(bytes, at, 8).long

    private companion object {
        const val HEADER_BYTES = 8
        const val LARGE_HEADER_BYTES = 16
        const val MAX_BOXES = 64
        const val MAX_CHPL_BYTES = 128 * 1024
        const val MAX_TABLE_BYTES = 64 * 1024
        const val MAX_TRACK_CHAPTERS = 512
        const val MAX_SAMPLE_BYTES = 1024
        const val SAMPLE_WINDOW_BYTES = 4 * 1024
        val FIRST_BOX_TYPES = setOf("ftyp", "moov", "mdat", "free", "wide", "skip")
        val TEXT_HANDLERS = setOf("text", "sbtl")
    }
}
