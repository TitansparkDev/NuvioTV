package com.nuvio.tv.ui.screens.player

import androidx.media3.common.PlaybackException
import com.nuvio.tv.ui.screens.player.RecoveryAction.NONE
import com.nuvio.tv.ui.screens.player.RecoveryAction.RENEW_DEBRID
import com.nuvio.tv.ui.screens.player.RecoveryAction.REOPEN_ORIGINAL
import com.nuvio.tv.ui.screens.player.RecoveryAction.SEARCH_ONCE
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException

class SourceRecoveryPolicyTest {

    private val reusedDebrid = LinkOrigin(reused = true, directDebrid = true)
    private val reusedAddonUrl = LinkOrigin(reused = true)
    private val playing = RecoveryAttempt(firstFrameRendered = true)
    private val starting = RecoveryAttempt(firstFrameRendered = false)

    private fun decide(
        error: SourceFailure,
        origin: LinkOrigin,
        positionMs: Long = minutes(20),
        lastRecoveryPositionMs: Long? = null,
        attempt: RecoveryAttempt = playing
    ) = SourceRecoveryPolicy.decide(error, origin, positionMs, lastRecoveryPositionMs, attempt)

    private fun minutes(count: Int): Long = count * 60_000L

    private fun status(code: Int) = SourceFailure(httpStatus = code)

    @Test
    fun `a reused debrid link rejected during playback is renewed once per ten minutes of position`() {
        listOf(403, 410).forEach { code ->
            assertEquals(RENEW_DEBRID, decide(status(code), reusedDebrid))
            assertEquals(NONE, decide(status(code), reusedDebrid, minutes(20), minutes(20)))
            assertEquals(NONE, decide(status(code), reusedDebrid, minutes(30) - 1, minutes(20)))
            assertEquals(NONE, decide(status(code), reusedDebrid, minutes(10) + 1, minutes(20)))
            assertEquals(RENEW_DEBRID, decide(status(code), reusedDebrid, minutes(30), minutes(20)))
        }
    }

    @Test
    fun `a debrid link that was neither reused nor warmed is renewed too`() {
        assertEquals(RENEW_DEBRID, decide(status(403), LinkOrigin(directDebrid = true)))
    }

    @Test
    fun `a reused or warmed add-on URL is opened again`() {
        assertEquals(REOPEN_ORIGINAL, decide(status(403), reusedAddonUrl))
        assertEquals(REOPEN_ORIGINAL, decide(status(410), LinkOrigin(warmed = true)))
    }

    @Test
    fun `a plain link is left to the existing handling`() {
        listOf(
            status(401), status(403), status(410), status(429), status(503),
            SourceFailure(kind = SourceFailure.Kind.TIMEOUT)
        ).forEach { failure ->
            assertEquals(NONE, decide(failure, LinkOrigin.PLAIN))
            assertEquals(NONE, decide(failure, LinkOrigin.PLAIN, attempt = starting))
        }
    }

    @Test
    fun `only link and connection failures are recovered`() {
        listOf(401, 403, 404, 410, 429, 500, 502, 503, 599).forEach { code ->
            assertEquals("status $code", REOPEN_ORIGINAL, decide(status(code), reusedAddonUrl))
        }
        listOf(400, 402, 416).forEach { code ->
            assertEquals("status $code", NONE, decide(status(code), reusedAddonUrl))
        }
        listOf(
            SourceFailure.Kind.CONNECTION_RESET,
            SourceFailure.Kind.TIMEOUT,
            SourceFailure.Kind.END_OF_STREAM
        ).forEach { kind ->
            assertEquals(kind.name, REOPEN_ORIGINAL, decide(SourceFailure(kind = kind), reusedAddonUrl))
        }
        listOf(SourceFailure.Kind.CONNECTION_FAILED, SourceFailure.Kind.OTHER).forEach { kind ->
            assertEquals(kind.name, NONE, decide(SourceFailure(kind = kind), reusedAddonUrl))
        }
    }

    @Test
    fun `a reused link still dead before the first frame is searched for once`() {
        fun afterRecovery(attempt: RecoveryAttempt, origin: LinkOrigin = reusedDebrid) =
            decide(status(403), origin, 0L, 0L, attempt)

        assertEquals(SEARCH_ONCE, afterRecovery(starting))
        assertEquals(NONE, afterRecovery(starting.copy(alreadySearched = true)))
        assertEquals(NONE, afterRecovery(starting.copy(torboxRefreshPending = true)))
        assertEquals(NONE, afterRecovery(playing))
        assertEquals(NONE, afterRecovery(starting, LinkOrigin(directDebrid = true)))
    }

    @Test
    fun `a reused link that cannot be reached at the start is searched for`() {
        val unreachable = SourceFailure(kind = SourceFailure.Kind.CONNECTION_FAILED)

        assertEquals(SEARCH_ONCE, decide(unreachable, reusedAddonUrl, attempt = starting))
    }

    @Test
    fun `connection failures are told apart by their causes`() {
        fun kind(cause: Throwable, errorCode: Int = PlaybackException.ERROR_CODE_IO_UNSPECIFIED) =
            SourceRecoveryPolicy.failureKind(errorCode, cause)

        assertEquals(SourceFailure.Kind.CONNECTION_RESET, kind(IOException(SocketException("Connection reset"))))
        assertEquals(SourceFailure.Kind.TIMEOUT, kind(IOException("chunk", SocketTimeoutException())))
        assertEquals(SourceFailure.Kind.END_OF_STREAM, kind(EOFException()))
        assertEquals(SourceFailure.Kind.END_OF_STREAM, kind(ProtocolException("unexpected end of stream")))
        assertEquals(
            SourceFailure.Kind.CONNECTION_FAILED,
            kind(SocketException("Connection refused"), PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        )
        assertEquals(
            SourceFailure.Kind.OTHER,
            kind(EOFException(), PlaybackException.ERROR_CODE_DECODING_FAILED)
        )
        assertEquals(
            SourceFailure.Kind.OTHER,
            kind(EOFException(), PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)
        )
    }

    @Test
    fun `mpv failures are read from its log`() {
        fun failure(log: String?, source: String = "end_file", status: Int? = null) =
            SourceRecoveryPolicy.mpvFailure(source, status, log, "loading failed")

        assertEquals(status(410), failure("[ffmpeg] https: HTTP error 410 Gone", status = 410))
        assertEquals(SourceFailure.Kind.CONNECTION_RESET, failure("tcp: Connection reset by peer").kind)
        assertEquals(SourceFailure.Kind.END_OF_STREAM, failure("https: Stream ends prematurely at 10").kind)
        assertEquals(SourceFailure.Kind.TIMEOUT, failure("tcp: Connection timed out").kind)
        assertEquals(SourceFailure.Kind.TIMEOUT, failure(null, source = "startup_stall").kind)
        assertEquals(SourceFailure.Kind.OTHER, failure(null).kind)
        assertEquals(SourceFailure(), failure("timeout", source = "surface_timeout", status = 403))
    }
}
