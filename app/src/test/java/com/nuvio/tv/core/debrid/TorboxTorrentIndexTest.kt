package com.nuvio.tv.core.debrid

import com.nuvio.tv.data.remote.dto.TorboxTorrentFileDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TorboxTorrentIndexTest {
    private var now = 0L
    private val index = TorboxTorrentIndex().apply { nowMs = { now } }
    private val files = listOf(TorboxTorrentFileDto(id = 1, name = "film.mkv", size = 5L))

    @Test
    fun `keys separate accounts, ignore hash case and never contain the api key`() {
        val key = requireNotNull(torboxTorrentKey("secret-key", "ABCDEF"))

        assertEquals(key, torboxTorrentKey(" secret-key ", "abcdef"))
        assertNotEquals(key, torboxTorrentKey("other-key", "abcdef"))
        assertTrue("secret-key" !in key)
    }

    @Test
    fun `the hash comes from the magnet link when it is not given`() {
        assertEquals(
            torboxTorrentKey("key", "abc123"),
            torboxTorrentKey("key", null, "magnet:?xt=urn:btih:ABC123&dn=film")
        )
        assertNull(torboxTorrentKey("key", " ", "https://example.com/film.torrent"))
    }

    @Test
    fun `entries expire after 24 hours`() {
        index.putTorrent("a", 7, files)

        now = DAY_MS - 1
        assertNotNull(index.get("a"))
        now = DAY_MS
        assertNull(index.get("a"))
    }

    @Test
    fun `the least recently used entry makes room beyond 1024`() {
        repeat(1_024) { index.putTorrent("hash$it", it, files) }
        index.get("hash0")

        index.putTorrent("one-more", 5_000, files)

        assertNotNull(index.get("hash0"))
        assertNull(index.get("hash1"))
        assertNotNull(index.get("one-more"))
    }

    @Test
    fun `a checkcached file list gains the torrent id and keeps its files`() {
        index.putCachedFiles("a", files)
        assertNull(index.get("a")?.torrentId)

        index.putTorrent("a", 7, emptyList())

        assertEquals(7, index.get("a")?.torrentId)
        assertEquals(files, index.get("a")?.files)
    }

    @Test
    fun `a checkcached file list never replaces files that came with a torrent`() {
        index.putTorrent("a", 7, files)

        index.putCachedFiles("a", listOf(TorboxTorrentFileDto(id = 99, name = "film.mkv")))

        assertEquals(files, index.get("a")?.files)
        assertEquals(7, index.get("a")?.torrentId)
    }

    @Test
    fun `another torrent id does not inherit the old torrent's files`() {
        index.putTorrent("a", 7, files)

        index.putTorrent("a", 8, emptyList())

        assertEquals(emptyList<TorboxTorrentFileDto>(), index.get("a")?.files)
    }

    @Test
    fun `a file list with a missing id is not kept`() {
        val partial = files + TorboxTorrentFileDto(id = null, name = "extra.mkv")

        index.putCachedFiles("a", partial)
        assertNull(index.get("a"))

        index.putTorrent("a", 7, partial)
        assertEquals(emptyList<TorboxTorrentFileDto>(), index.get("a")?.files)
    }

    @Test
    fun `remove drops only that entry`() {
        index.putTorrent("a", 7, files)
        index.putTorrent("b", 8, files)

        index.remove("a")

        assertNull(index.get("a"))
        assertNotNull(index.get("b"))
    }

    private companion object {
        const val DAY_MS = 24L * 60L * 60L * 1000L
    }
}
