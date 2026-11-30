package com.nuvio.tv.data.local

import com.nuvio.tv.core.debrid.DirectDebridIdentity
import com.nuvio.tv.core.debrid.directDebridIdentityOf
import com.nuvio.tv.core.debrid.hasDebridDeliveryLink
import com.nuvio.tv.core.debrid.toDirectDebridStream
import com.nuvio.tv.data.local.StreamLinkReusePolicy.Decision
import com.nuvio.tv.domain.model.Stream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val NOW = 1_000_000_000_000L
private const val HOUR = 60L * 60L * 1000L
private const val DAY = 24L * HOUR
private const val ADDON_URL = "https://addon.example/play/1"
private const val CDN_URL = "https://cdn.example/file.mkv?token=abc"
private const val HASH = "0123456789abcdef0123456789abcdef01234567"

class StreamLinkCacheReuseTest {

    private val identity = DirectDebridIdentity(
        provider = "torbox",
        infoHash = HASH,
        fileIdx = 2,
        filename = "Show.S01E03.mkv",
        season = 1,
        episode = 3
    )

    private fun entry(
        url: String = ADDON_URL,
        originalUrl: String? = ADDON_URL,
        issuedAtMs: Long = NOW - HOUR,
        cachedAtMs: Long = NOW,
        directDebrid: DirectDebridIdentity? = null,
        infoHash: String? = null
    ) = CachedStreamLink(
        url = url,
        streamName = "1080p",
        headers = emptyMap(),
        cachedAtMs = cachedAtMs,
        infoHash = infoHash,
        issuedAtMs = issuedAtMs,
        originalUrl = originalUrl,
        directDebrid = directDebrid
    )

    private fun decide(entry: CachedStreamLink, maxAgeMs: Long = DAY) =
        StreamLinkReusePolicy.decide(entry, maxAgeMs, NOW)

    @Test
    fun `a direct debrid entry is resolved again and never replayed`() {
        val saved = entry(url = CDN_URL, originalUrl = null, issuedAtMs = NOW - 1, directDebrid = identity)

        assertEquals(Decision.Resolve(identity), decide(saved))
        // The 2 hour cap on moved links does not apply: nothing saved is opened.
        assertEquals(
            Decision.Resolve(identity),
            decide(saved.copy(originalUrl = ADDON_URL, issuedAtMs = NOW - 3 * HOUR))
        )
        assertEquals(Decision.Expired, decide(saved.copy(issuedAtMs = NOW - DAY)))
    }

    @Test
    fun `an add-on URL replays the original URL within the cache hours`() {
        val saved = entry(url = "https://addon.example/play/2", issuedAtMs = NOW - DAY + 1)

        assertEquals(Decision.Replay(ADDON_URL), decide(saved))
        assertEquals(Decision.Expired, decide(saved.copy(issuedAtMs = NOW - DAY)))
    }

    @Test
    fun `a link saved from another host is capped at two hours and replays the add-on URL`() {
        val saved = entry(url = CDN_URL, issuedAtMs = NOW - 2 * HOUR + 1)

        assertEquals(Decision.Replay(ADDON_URL), decide(saved))
        assertEquals(Decision.Expired, decide(saved.copy(issuedAtMs = NOW - 2 * HOUR - 1)))
        // A shorter user window still wins.
        assertEquals(Decision.Expired, decide(saved, maxAgeMs = HOUR))
    }

    @Test
    fun `the age counts from when the link was issued, not when the entry was last written`() {
        assertEquals(Decision.Expired, decide(entry(issuedAtMs = NOW - DAY - 1, cachedAtMs = NOW)))
    }

    @Test
    fun `a legacy entry without an issue time is dated by when it was saved`() {
        val legacy = entry(originalUrl = null, issuedAtMs = 0L, cachedAtMs = NOW - 3 * HOUR)

        assertEquals(Decision.Replay(ADDON_URL), decide(legacy))
        assertEquals(Decision.Expired, decide(legacy.copy(cachedAtMs = NOW - DAY)))
    }

    @Test
    fun `an entry without an issue time is expired when it is debrid or moved host`() {
        assertEquals(Decision.Expired, decide(entry(issuedAtMs = 0L, directDebrid = identity)))
        assertEquals(Decision.Expired, decide(entry(url = CDN_URL, issuedAtMs = 0L)))
    }

    @Test
    fun `a torrent entry is opened from its info hash`() {
        val torrent = entry(url = "", originalUrl = null, infoHash = HASH)

        assertEquals(Decision.Replay(""), decide(torrent))
    }

    @Test
    fun `a subtitle metadata rewrite keeps the issue time and link identity`() {
        val saved = entry(url = CDN_URL, originalUrl = null, issuedAtMs = NOW - 5 * HOUR, directDebrid = identity)

        val rewritten = StreamLinkReusePolicy.withVideoMetadata(saved, "hash", 42L)

        assertEquals(saved.copy(videoHash = "hash", videoSize = 42L), rewritten)
        assertEquals(NOW - 5 * HOUR, rewritten.issuedAtMs)
    }

    @Test
    fun `a metadata rewrite only touches the entry of what is playing`() {
        val asSaved = { url: String, _: Map<String, String> -> url.replace("user@", "") }
        val saved = entry(url = CDN_URL, originalUrl = "https://user@addon.example/play/1")
        fun matches(playingUrl: String) = StreamLinkReusePolicy.isSavedFor(saved, playingUrl, null, asSaved)

        assertTrue(matches(CDN_URL))
        assertTrue("a replayed original URL, as the player opens it", matches(ADDON_URL))
        assertFalse(matches("https://addon.example/play/other"))

        val torrent = entry(url = "", originalUrl = null, infoHash = HASH)
        assertTrue(StreamLinkReusePolicy.isSavedFor(torrent, "http://127.0.0.1/t", HASH.uppercase(), asSaved))
        assertFalse(StreamLinkReusePolicy.isSavedFor(saved, "http://127.0.0.1/t", HASH, asSaved))
    }

    @Test
    fun `a redirect keeps the original URL and dates a changed URL anew`() {
        val saved = entry(issuedAtMs = NOW - HOUR)

        val moved = StreamLinkReusePolicy.afterRedirect(saved, ADDON_URL, CDN_URL, NOW)
        assertEquals(StreamLinkReusePolicy.LinkOrigin(ADDON_URL, NOW), moved)

        // A second hop still points back at the first add-on URL.
        val again = StreamLinkReusePolicy.afterRedirect(
            saved.copy(url = "https://addon.example/play/2"), "https://addon.example/play/2", CDN_URL, NOW
        )
        assertEquals(ADDON_URL, again.originalUrl)

        val unchanged = StreamLinkReusePolicy.afterRedirect(saved.copy(url = CDN_URL), ADDON_URL, CDN_URL, NOW)
        assertEquals(StreamLinkReusePolicy.LinkOrigin(ADDON_URL, NOW - HOUR), unchanged)
    }

    @Test
    fun `a redirect does not take the original URL from another release's entry`() {
        val other = entry(url = "https://other.example/9", originalUrl = "https://other.example/9")

        val origin = StreamLinkReusePolicy.afterRedirect(other, ADDON_URL, CDN_URL, NOW)

        assertEquals(StreamLinkReusePolicy.LinkOrigin(ADDON_URL, NOW), origin)
    }

    @Test
    fun `a resolved torrent stream gives an identity that resolves the same file`() {
        val resolved = stream(url = CDN_URL, infoHash = HASH, fileIdx = 2, debridResolved = true)

        val saved = directDebridIdentityOf(resolved, "torbox", season = 1, episode = 3, filename = "Show.S01E03.mkv")

        assertTrue(resolved.hasDebridDeliveryLink())
        assertEquals(identity, saved)
        val again = identity.toDirectDebridStream()
        assertTrue(again.isDirectDebrid())
        assertNull(again.getStreamUrl())
        assertEquals(identity, directDebridIdentityOf(again, "torbox", 1, 3))
    }

    @Test
    fun `an add-on stream is not a debrid link and one without a hash has no identity`() {
        val addonStream = stream(url = ADDON_URL, infoHash = HASH)

        assertFalse(addonStream.hasDebridDeliveryLink())
        assertNull(directDebridIdentityOf(stream(url = CDN_URL, debridResolved = true), "torbox", null, null))
    }

    private fun stream(
        url: String,
        infoHash: String? = null,
        fileIdx: Int? = null,
        debridResolved: Boolean = false
    ) = Stream(
        name = "1080p",
        title = null,
        description = null,
        url = url,
        ytId = null,
        infoHash = infoHash,
        fileIdx = fileIdx,
        externalUrl = null,
        behaviorHints = null,
        addonName = "Addon",
        addonLogo = null,
        debridResolved = debridResolved
    )
}
