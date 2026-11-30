package com.nuvio.tv.ui.screens.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class Mp4ChapterLoaderTest {

    @Test
    fun `reads the nero chapter list`() {
        val result = load(chplMp4())

        assertEquals(
            listOf(PlayerChapter(0L, "Opening"), PlayerChapter(90_500L, "Épisode"), PlayerChapter(1_200_000L, null)),
            result
        )
    }

    @Test
    fun `reads a version 0 chapter list`() {
        val file = ftyp() + box("moov", box("udta", chpl(version = 0, 0L to "One", 5_000L to "Two")))

        assertEquals(listOf(PlayerChapter(0L, "One"), PlayerChapter(5_000L, "Two")), load(file))
    }

    @Test
    fun `reads the chapter text track`() {
        assertEquals(TRACK_CHAPTERS, load(chapterTrackMp4()))
    }

    @Test
    fun `reads a chapter text track with 64-bit chunk offsets`() {
        assertEquals(TRACK_CHAPTERS, load(chapterTrackMp4(wideOffsets = true)))
    }

    @Test
    fun `finds moov after large media data with a few small requests`() {
        val media = box("mdat", ByteArray(3 * 1024 * 1024))
        val file = ftyp() + media + box("moov", box("udta", chpl(version = 1, 0L to "One", 5_000L to "Two")))
        val requests = mutableListOf<Pair<Long, Int>>()

        val result = load(file, requests)

        assertEquals(listOf("One", "Two"), result.map { it.title })
        assertEquals(listOf(0L, (ftyp().size + media.size).toLong()), requests.map { it.first })
        assertTrue(requests.all { it.second <= 64 * 1024 })
    }

    @Test
    fun `skips large sample tables without downloading them`() {
        val bigTrack = box("trak", tkhd(1), box("mdia", box("free", ByteArray(1024 * 1024))))
        val file = ftyp() + box("moov", bigTrack, box("udta", chpl(version = 1, 0L to "One", 5_000L to "Two")))
        val requests = mutableListOf<Pair<Long, Int>>()

        val result = load(file, requests)

        assertEquals(listOf("One", "Two"), result.map { it.title })
        assertEquals(2, requests.size)
    }

    @Test
    fun `file without chapters gives an empty list in one attempt`() {
        val file = ftyp() + box("moov", box("mvhd", ByteArray(100)), videoTrack(chapterTrackId = null))
        val requests = mutableListOf<Pair<Long, Int>>()

        val result = load(file, requests)

        assertTrue(result.isEmpty())
        assertEquals(1, requests.size)
    }

    @Test
    fun `chapter reference to a track that is not text gives an empty list`() {
        val file = ftyp() + box("moov", videoTrack(chapterTrackId = 1))

        assertTrue(load(file).isEmpty())
    }

    @Test
    fun `non mp4 file gives an empty list`() {
        val file = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(200) { 7 }

        assertTrue(load(file).isEmpty())
    }

    @Test
    fun `every truncation of a chapter list file gives an empty list`() {
        assertEveryTruncationIsEmpty(chplMp4())
    }

    @Test
    fun `every truncation of a chapter track file gives an empty list`() {
        assertEveryTruncationIsEmpty(chapterTrackMp4())
    }

    @Test
    fun `chapter list claiming more entries than it holds gives an empty list`() {
        val payload = bytes {
            writeInt(0x01000000)
            writeInt(0)
            writeByte(5)
            writeLong(0L)
            writeByte(0)
        }

        assertTrue(load(ftyp() + box("moov", box("udta", box("chpl", payload)))).isEmpty())
    }

    @Test
    fun `box sizes smaller than their header or overflowing give an empty list`() {
        val tiny = bytes { writeInt(3); writeBytes("moov") }
        val huge = bytes { writeInt(1); writeBytes("free"); writeLong(Long.MAX_VALUE) }

        assertTrue(load(ftyp() + tiny + ByteArray(32)).isEmpty())
        assertTrue(load(ftyp() + huge + ByteArray(32)).isEmpty())
    }

    @Test
    fun `retries transient failure and succeeds on subsequent attempt`() = runBlocking {
        val file = chplMp4()
        var attempts = 0

        val result = Mp4ChapterLoader.loadWithFetcher(
            url = URL,
            headers = emptyMap(),
            retryDelaysMs = listOf(0L, 0L)
        ) { url, _, _, _ ->
            attempts++
            if (attempts == 1) {
                MatroskaChapterLoader.RangeFetchResult.TransientFailure("http_429")
            } else {
                MatroskaChapterLoader.RangeFetchResult.Success(file, url)
            }
        }

        assertEquals(2, attempts)
        assertEquals(3, result.size)
    }

    @Test
    fun `does not retry permanent http failure`() = runBlocking {
        var attempts = 0

        val result = Mp4ChapterLoader.loadWithFetcher(
            url = URL,
            headers = emptyMap(),
            retryDelaysMs = listOf(0L, 0L)
        ) { _, _, _, _ ->
            attempts++
            MatroskaChapterLoader.RangeFetchResult.PermanentFailure("http_404")
        }

        assertTrue(result.isEmpty())
        assertEquals(1, attempts)
    }

    @Test
    fun `picks the loader from the container type or the extension`() {
        val mp4 = ExoChapterContainer.MP4
        val matroska = ExoChapterContainer.MATROSKA

        assertEquals(mp4, exoChapterContainer("video/mp4", "https://host/stream", null))
        assertEquals(mp4, exoChapterContainer("video/quicktime", "https://host/stream", null))
        assertEquals(matroska, exoChapterContainer("video/x-matroska", "https://host/a.mp4", null))
        assertEquals(matroska, exoChapterContainer("video/webm", "https://host/stream", null))
        assertEquals(mp4, exoChapterContainer(null, "https://host/a.M4V?token=x.mkv", null))
        assertEquals(mp4, exoChapterContainer(null, "https://host/stream", "Movie.mov"))
        assertEquals(matroska, exoChapterContainer(null, "https://host.mp4/stream", null))
        assertNull(exoChapterContainer("video/mp2t", "https://host/a.ts", null))
        assertNull(exoChapterContainer("video/mp4", "https://host/index.m3u8?a=1", null))
    }

    private fun load(file: ByteArray, requests: MutableList<Pair<Long, Int>> = mutableListOf()): List<PlayerChapter> =
        runBlocking {
            Mp4ChapterLoader.loadWithFetcher(url = URL, headers = emptyMap(), retryDelaysMs = emptyList()) { url, _, start, length ->
                requests += start to length
                if (start >= file.size) {
                    MatroskaChapterLoader.RangeFetchResult.PermanentFailure("http_416")
                } else {
                    val end = minOf(file.size.toLong(), start + length).toInt()
                    MatroskaChapterLoader.RangeFetchResult.Success(file.copyOfRange(start.toInt(), end), url)
                }
            }
        }

    private fun assertEveryTruncationIsEmpty(file: ByteArray) {
        assertTrue(load(file).isNotEmpty())
        for (length in 0 until file.size) {
            assertEquals("prefix of $length bytes", emptyList<PlayerChapter>(), load(file.copyOf(length)))
        }
    }

    private fun chplMp4(): ByteArray =
        ftyp() + box("moov", box("udta", chpl(version = 1, 0L to "Opening", 90_500L to "Épisode", 1_200_000L to "")))

    /**
     * A video track naming track 2 as its chapters. The three text samples sit in two chunks after
     * `moov`: two back to back, then a gap before the third. The second is UTF-16, the third has an
     * `encd` box after its text.
     */
    private fun chapterTrackMp4(wideOffsets: Boolean = false): ByteArray {
        val first = textSample("Cold open".toByteArray(Charsets.UTF_8))
        val second = textSample("Titles".toByteArray(Charsets.UTF_16))
        val third = textSample("Credits".toByteArray(Charsets.UTF_8)) + box("encd", bytes { writeInt(256) })
        val gap = ByteArray(10_000)

        fun moov(dataStart: Long): ByteArray {
            val chunks = listOf(dataStart, dataStart + first.size + second.size + gap.size)
            val chunkTable = box(if (wideOffsets) "co64" else "stco", bytes {
                writeInt(0)
                writeInt(chunks.size)
                chunks.forEach { if (wideOffsets) writeLong(it) else writeInt(it.toInt()) }
            })
            val stbl = box(
                "stbl",
                // 600 units per second: 0 s, 30 s, 90 s.
                box("stts", ints(0, 2, 1, 18_000, 2, 36_000)),
                box("stsz", ints(0, 0, 3, first.size, second.size, third.size)),
                box("stsc", ints(0, 2, 1, 2, 1, 2, 1, 1)),
                chunkTable
            )
            val textTrack = box(
                "trak",
                tkhd(2),
                box("mdia", box("mdhd", ints(0, 0, 0, 600, 0, 0)), hdlr("text"), box("minf", stbl))
            )
            return box("moov", box("mvhd", ByteArray(100)), videoTrack(chapterTrackId = 2), textTrack)
        }

        // Offsets have a fixed width, so moov's size does not depend on their values.
        val mediaStart = ftyp().size + moov(0L).size + 8
        return ftyp() + moov(mediaStart.toLong()) + box("mdat", first, second, gap, third)
    }

    private fun videoTrack(chapterTrackId: Int?): ByteArray {
        val reference = chapterTrackId?.let { box("tref", box("chap", ints(it))) } ?: ByteArray(0)
        return box("trak", tkhd(1), reference, box("mdia", hdlr("vide")))
    }

    private fun tkhd(trackId: Int): ByteArray = box("tkhd", ints(0, 0, 0, trackId, 0))

    private fun hdlr(type: String): ByteArray = box("hdlr", bytes {
        writeInt(0)
        writeInt(0)
        writeBytes(type)
        write(ByteArray(13))
    })

    private fun textSample(text: ByteArray): ByteArray = bytes {
        writeShort(text.size)
        write(text)
    }

    private fun chpl(version: Int, vararg chapters: Pair<Long, String>): ByteArray = box("chpl", bytes {
        writeInt(version shl 24)
        if (version != 0) writeInt(0)
        writeByte(chapters.size)
        chapters.forEach { (startMs, title) ->
            writeLong(startMs * 10_000L)
            val encoded = title.toByteArray(Charsets.UTF_8)
            writeByte(encoded.size)
            write(encoded)
        }
    })

    private fun ftyp(): ByteArray = box("ftyp", bytes { writeBytes("isom"); writeInt(512); writeBytes("isommp41") })

    private fun box(type: String, vararg payload: ByteArray): ByteArray = bytes {
        writeInt(8 + payload.sumOf { it.size })
        writeBytes(type)
        payload.forEach { write(it) }
    }

    private fun ints(vararg values: Int): ByteArray = bytes { values.forEach { writeInt(it) } }

    private fun bytes(block: DataOutputStream.() -> Unit): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).block()
        return output.toByteArray()
    }

    private companion object {
        const val URL = "https://debrid.example.com/stream.mp4"
        val TRACK_CHAPTERS = listOf(
            PlayerChapter(0L, "Cold open"),
            PlayerChapter(30_000L, "Titles"),
            PlayerChapter(90_000L, "Credits")
        )
    }
}
