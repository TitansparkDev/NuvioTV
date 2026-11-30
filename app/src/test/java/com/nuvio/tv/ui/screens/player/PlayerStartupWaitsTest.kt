package com.nuvio.tv.ui.screens.player

import androidx.lifecycle.SavedStateHandle
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.ui.navigation.Screen
import com.nuvio.tv.ui.screens.stream.LastLinkSaves
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.Collections

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerStartupWaitsTest {

    @Test
    fun `the settle sleep is skipped on a fresh controller and follows each release once`() {
        val settle = EngineReleaseSettle()
        assertEquals(0L, settle.takeSettleDelayMs())

        settle.onEngineReleased()
        settle.onEngineReleased()

        assertEquals(120L, settle.takeSettleDelayMs())
        assertEquals(0L, settle.takeSettleDelayMs())
    }

    @Test
    fun `a Continue Watching launch with a resume position never waits for progress`() = runTest {
        val card = LaunchResume.from(progress(position = 600_000L))!!.toWatchProgress(
            contentId = "tt1", contentType = "movie", name = "A", videoId = "tt1", season = null, episode = null
        )
        var used: WatchProgress? = null
        var loaded = false

        PlayerStartupWaits.resume(
            cardResume = card,
            useCardResume = { used = it },
            loadSaved = {
                loaded = true
                awaitCancellation()
            }
        )

        assertSame(card, used)
        assertEquals(600_000L, used!!.resolveResumePosition(used!!.duration))
        assertFalse(loaded)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a launch without a resume position loads saved progress`() = runTest {
        var loaded = false

        PlayerStartupWaits.resume(cardResume = null, useCardResume = { error("no card") }) { loaded = true }

        assertEquals(true, loaded)
    }

    @Test
    fun `a slow first progress value is waited for 1500 ms and then local progress is used`() = runTest {
        val value = PlayerStartupWaits.firstProgressOrLocal(
            first = {
                delay(30_000L)
                "provider"
            },
            local = { "local" }
        )

        assertEquals("local", value)
        assertEquals(1_500L, currentTime)
    }

    @Test
    fun `a prompt first progress value is used, even when it says there is none`() = runTest {
        val found = PlayerStartupWaits.firstProgressOrLocal(
            first = {
                delay(200L)
                "provider"
            },
            local = { error("not needed") }
        )
        val none = PlayerStartupWaits.firstProgressOrLocal<String>(
            first = { null },
            local = { error("not needed") }
        )

        assertEquals("provider", found)
        assertNull(none)
        assertEquals(200L, currentTime)
    }

    @Test
    fun `a card gives a resume point only when there is somewhere to resume`() {
        assertEquals(LaunchResume(600_000L, 3_600_000L), LaunchResume.from(progress(position = 600_000L)))
        assertEquals(
            LaunchResume(0L, 0L, 42f),
            LaunchResume.from(progress(position = 0L, duration = 0L, percent = 42f))
        )
        assertNull(LaunchResume.from(progress(position = 0L)))
        assertNull(LaunchResume.from(progress(position = 3_590_000L)))
    }

    @Test
    fun `the stream route carries the card's resume point`() {
        val route = Screen.Stream.createRoute(
            videoId = "tt1", contentType = "movie", title = "A",
            resume = LaunchResume(600_000L, 3_600_000L, 16.5f)
        )
        val without = Screen.Stream.createRoute(videoId = "tt1", contentType = "movie", title = "A")

        assertEquals(LaunchResume(600_000L, 3_600_000L, 16.5f), LaunchResume.fromRoute(queryOf(route)::get))
        assertNull(LaunchResume.fromRoute(queryOf(without)::get))
        listOf(LaunchResume.POSITION_ARG, LaunchResume.DURATION_ARG, LaunchResume.PERCENT_ARG).forEach { name ->
            assertEquals(true, Screen.Stream.route.contains("$name={$name}"))
            assertEquals(true, Screen.Player.route.contains("$name={$name}"))
        }
    }

    @Test
    fun `the player takes its resume point once, so a restored player uses saved progress`() {
        val handle = SavedStateHandle(
            mapOf(
                LaunchResume.POSITION_ARG to "600000",
                LaunchResume.DURATION_ARG to "3600000",
                LaunchResume.PERCENT_ARG to ""
            )
        )

        assertEquals(LaunchResume(600_000L, 3_600_000L), LaunchResume.take(handle))
        assertNull(LaunchResume.take(handle))
    }

    @Test
    fun `a last-link save is not waited for and outlives the caller that started it`() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val screen = launch {
            LastLinkSaves.launch {
                release.await()
                saved.complete(Unit)
            }
            started.complete(Unit)
            awaitCancellation()
        }
        withTimeout(5_000L) { started.await() }
        assertFalse(saved.isCompleted)

        screen.cancelAndJoin()
        release.complete(Unit)

        withTimeout(5_000L) { saved.await() }
    }

    @Test
    fun `last-link saves are written in the order made, even when the first one pauses`() = runBlocking {
        val writes = Collections.synchronizedList(mutableListOf<String>())
        val lookup = CompletableDeferred<Unit>()

        val first = LastLinkSaves.launch {
            lookup.await()
            writes += "first"
        }
        val second = LastLinkSaves.launch { writes += "second" }
        lookup.complete(Unit)

        withTimeout(5_000L) { joinAll(first, second) }
        assertEquals(listOf("first", "second"), writes.toList())
    }

    private fun queryOf(route: String): Map<String, String> =
        route.substringAfter('?').split('&').associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun progress(position: Long, duration: Long = 3_600_000L, percent: Float? = null) = WatchProgress(
        contentId = "tt1",
        contentType = "movie",
        name = "A",
        poster = null,
        backdrop = null,
        logo = null,
        videoId = "tt1",
        season = null,
        episode = null,
        episodeTitle = null,
        position = position,
        duration = duration,
        lastWatched = 1L,
        progressPercent = percent
    )
}
