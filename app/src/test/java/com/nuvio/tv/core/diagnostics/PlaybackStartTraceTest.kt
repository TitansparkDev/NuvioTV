package com.nuvio.tv.core.diagnostics

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PlaybackStartTraceTest {
    private var nowMs = 0L
    private lateinit var originalClock: () -> Long

    @Before
    fun setUp() {
        originalClock = PlaybackStartTrace.clock
        PlaybackStartTrace.clock = { nowMs }
        PlaybackStartTrace.reset()
    }

    @After
    fun tearDown() {
        PlaybackStartTrace.reset()
        PlaybackStartTrace.clock = originalClock
    }

    @Test
    fun `phase deltas and total are measured from the previous mark`() {
        nowMs = 1_000
        PlaybackStartTrace.begin(StartEntry.DETAILS)
        PlaybackStartTrace.mark(StartPhase.PLAY_PRESSED)
        nowMs = 1_250
        PlaybackStartTrace.mark(StartPhase.SEARCH_STARTED)
        nowMs = 1_950
        PlaybackStartTrace.mark(StartPhase.FIRST_SOURCE_ANSWERED, "Torrentio")
        nowMs = 3_400
        PlaybackStartTrace.mark(StartPhase.FIRST_FRAME)

        val summary = PlaybackStartTrace.recent().single()
        assertEquals(StartEntry.DETAILS, summary.entry)
        assertEquals(2_400L, summary.totalMs)
        assertEquals(
            listOf(
                StartPhaseDelta(StartPhase.PLAY_PRESSED, 0),
                StartPhaseDelta(StartPhase.SEARCH_STARTED, 250),
                StartPhaseDelta(StartPhase.FIRST_SOURCE_ANSWERED, 700, "Torrentio"),
                StartPhaseDelta(StartPhase.FIRST_FRAME, 1_450)
            ),
            summary.phases
        )
    }

    @Test
    fun `first frame and error finish the attempt`() {
        PlaybackStartTrace.begin(StartEntry.CONTINUE_WATCHING)
        PlaybackStartTrace.mark(StartPhase.PLAY_PRESSED)
        assertTrue(PlaybackStartTrace.recent().isEmpty())

        PlaybackStartTrace.mark(StartPhase.FIRST_FRAME)
        PlaybackStartTrace.mark(StartPhase.ERROR, "later")
        assertEquals(1, PlaybackStartTrace.recent().size)

        PlaybackStartTrace.begin(StartEntry.STREAM_PICKER)
        PlaybackStartTrace.mark(StartPhase.ERROR, "status_403")
        assertEquals(
            listOf(StartEntry.STREAM_PICKER, StartEntry.CONTINUE_WATCHING),
            PlaybackStartTrace.recent().map { it.entry }
        )
    }

    @Test
    fun `only the first mark of a phase counts`() {
        PlaybackStartTrace.begin(StartEntry.DETAILS)
        nowMs = 100
        PlaybackStartTrace.mark(StartPhase.SEARCH_STARTED)
        nowMs = 500
        PlaybackStartTrace.mark(StartPhase.SEARCH_STARTED)
        nowMs = 700
        PlaybackStartTrace.mark(StartPhase.FIRST_FRAME)

        assertEquals(listOf(100L, 600L), PlaybackStartTrace.recent().single().phases.map { it.deltaMs })
    }

    @Test
    fun `the ring keeps the last ten, newest first`() {
        repeat(12) { index ->
            nowMs = 0
            PlaybackStartTrace.begin(StartEntry.OTHER)
            nowMs = index.toLong()
            PlaybackStartTrace.mark(StartPhase.FIRST_FRAME)
        }

        assertEquals((11L downTo 2L).toList(), PlaybackStartTrace.recent().map { it.totalMs })
    }

    @Test
    fun `marks without begin are ignored`() {
        PlaybackStartTrace.mark(StartPhase.PLAY_PRESSED)
        PlaybackStartTrace.mark(StartPhase.FIRST_FRAME)
        PlaybackStartTrace.mark(StartPhase.ERROR)

        assertTrue(PlaybackStartTrace.recent().isEmpty())
    }

    @Test
    fun `a summary never holds a link or a long token`() {
        PlaybackStartTrace.begin(StartEntry.DETAILS)
        PlaybackStartTrace.mark(StartPhase.SEARCH_STARTED, "https://addon.example/token/manifest.json")
        PlaybackStartTrace.mark(StartPhase.FIRST_SOURCE_ANSWERED, "HTTP://addon.example")
        PlaybackStartTrace.mark(StartPhase.RESOLVE_STARTED, "0123456789abcdef0123456789abcdef01234567")
        PlaybackStartTrace.mark(StartPhase.RESOLVE_FINISHED, "api_key=secret")
        PlaybackStartTrace.mark(StartPhase.FIRST_FRAME)

        val summary = PlaybackStartTrace.recent().single()
        summary.phases.forEach { assertNull(it.detail) }
        assertFalse(summary.toLogLine().contains("http", ignoreCase = true))
        assertFalse(summary.toString().contains("http", ignoreCase = true))
    }
}
