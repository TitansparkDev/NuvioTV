package com.nuvio.tv.ui.screens.player

import androidx.media3.common.PlaybackException
import com.nuvio.tv.core.debrid.DirectDebridIdentity
import java.io.EOFException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException
import kotlin.math.abs

/** Where the link now playing came from. Only a [isPlain] link is never recovered. */
internal data class LinkOrigin(
    /** Opened from the reuse-last-link cache. */
    val reused: Boolean = false,
    /** Warmed up before playback started. */
    val warmed: Boolean = false,
    /** A debrid delivery link whose file can be asked for again. */
    val directDebrid: Boolean = false
) {
    val isPlain: Boolean get() = !reused && !warmed && !directDebrid

    companion object {
        val PLAIN = LinkOrigin()
    }
}

/** What went wrong with a link, in the terms both player engines can report. */
internal data class SourceFailure(
    val httpStatus: Int? = null,
    /** Set when there is no HTTP status. */
    val kind: Kind = Kind.OTHER,
    val retryAfterMs: Long? = null
) {
    enum class Kind { CONNECTION_RESET, TIMEOUT, END_OF_STREAM, CONNECTION_FAILED, OTHER }
}

/** How far the current playback attempt has got. */
internal data class RecoveryAttempt(
    val firstFrameRendered: Boolean = false,
    /** The one source search for a dead reused link has run. */
    val alreadySearched: Boolean = false,
    /** The prepared TorBox link refresh still applies to this failure. */
    val torboxRefreshPending: Boolean = false
)

internal enum class RecoveryAction { RENEW_DEBRID, REOPEN_ORIGINAL, SEARCH_ONCE, NONE }

/** What recovery knows about the link now playing. Another link gets a new one. */
internal class RecoverySource(
    /** The URL the player was asked to open, before any redirect or warm-up substitution. */
    var url: String,
    val reused: Boolean,
    val warmed: Boolean,
    val debridIdentity: DirectDebridIdentity?
) {
    val origin: LinkOrigin
        get() = LinkOrigin(reused = reused, warmed = warmed, directDebrid = debridIdentity != null)

    /** The last position the player reported while this link showed video; 0 until then. */
    var lastShownPositionMs = 0L

    var lastRecoveryPositionMs: Long? = null
    var searched = false

    /** True once this link has shown video, which a rebuild of the player does not undo. */
    var hasShownVideo = false

    /** Set while a recovered playback has yet to show its first frame. */
    var awaitingRecoveredFrame = false
}

/** Decides how a failed link is replaced without showing an error. */
internal object SourceRecoveryPolicy {
    /** At most one silent recovery within this much playback position. */
    const val RECOVERY_SPACING_MS = 10L * 60L * 1000L

    /** The longest a host's Retry-After is waited for. */
    const val MAX_RETRY_AFTER_MS = 5_000L

    private val RECOVERABLE_STATUSES = setOf(401, 403, 404, 410, 429)

    fun decide(
        error: SourceFailure,
        origin: LinkOrigin,
        positionMs: Long,
        lastRecoveryPositionMs: Long?,
        attempt: RecoveryAttempt
    ): RecoveryAction {
        if (origin.isPlain) return RecoveryAction.NONE
        val spaced = lastRecoveryPositionMs == null ||
            abs(positionMs - lastRecoveryPositionMs) >= RECOVERY_SPACING_MS
        if (spaced && isRecoverable(error)) {
            return if (origin.directDebrid) RecoveryAction.RENEW_DEBRID else RecoveryAction.REOPEN_ORIGINAL
        }
        val search = ReusedLinkFallbackPolicy.shouldSearchAgain(
            error = error,
            fromReusedLink = origin.reused,
            firstFrameRendered = attempt.firstFrameRendered,
            alreadySearched = attempt.alreadySearched,
            torboxRefreshPending = attempt.torboxRefreshPending
        )
        return if (search) RecoveryAction.SEARCH_ONCE else RecoveryAction.NONE
    }

    private fun isRecoverable(error: SourceFailure): Boolean {
        val status = error.httpStatus
        if (status != null) return status in RECOVERABLE_STATUSES || status in 500..599
        return when (error.kind) {
            SourceFailure.Kind.CONNECTION_RESET,
            SourceFailure.Kind.TIMEOUT,
            SourceFailure.Kind.END_OF_STREAM -> true
            SourceFailure.Kind.CONNECTION_FAILED,
            SourceFailure.Kind.OTHER -> false
        }
    }

    fun failureOf(error: PlaybackException): SourceFailure {
        val response = error.findInvalidResponseCodeException()
            ?: return SourceFailure(kind = failureKind(error.errorCode, error.cause))
        return SourceFailure(
            httpStatus = response.responseCode,
            retryAfterMs = retryAfterMs(response.headerFields)
        )
    }

    /** What an ExoPlayer error without an HTTP status says about the connection. */
    fun failureKind(errorCode: Int, cause: Throwable?): SourceFailure.Kind {
        // Decoder, renderer and format errors say nothing about the link.
        if (errorCode !in PlaybackException.ERROR_CODE_IO_UNSPECIFIED until
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
        ) {
            return SourceFailure.Kind.OTHER
        }
        generateSequence(cause) { it.cause }.take(MAX_CAUSE_DEPTH).forEach { current ->
            if (current is SocketTimeoutException || current is TimeoutException) return SourceFailure.Kind.TIMEOUT
            val message = current.message.orEmpty().lowercase()
            if (CONNECTION_RESET_WORDS.any(message::contains) ||
                current.javaClass.simpleName == "StreamResetException"
            ) {
                return SourceFailure.Kind.CONNECTION_RESET
            }
            if (current is EOFException || END_OF_STREAM_WORDS.any(message::contains)) {
                return SourceFailure.Kind.END_OF_STREAM
            }
        }
        return when (errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> SourceFailure.Kind.TIMEOUT
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> SourceFailure.Kind.CONNECTION_FAILED
            else -> SourceFailure.Kind.OTHER
        }
    }

    /**
     * An mpv error. [source] is what reported it, [httpStatus] and [logText] come from mpv's own
     * log, which is all it says about why a link failed.
     */
    fun mpvFailure(source: String, httpStatus: Int?, logText: String?, fileError: String?): SourceFailure {
        // The video surface never appeared: the link was not tried.
        if (source == "surface_timeout") return SourceFailure()
        if (httpStatus != null && httpStatus >= 400) return SourceFailure(httpStatus = httpStatus)
        val text = "${logText.orEmpty()}\n${fileError.orEmpty()}".lowercase()
        val kind = when {
            CONNECTION_RESET_WORDS.any(text::contains) -> SourceFailure.Kind.CONNECTION_RESET
            END_OF_STREAM_WORDS.any(text::contains) -> SourceFailure.Kind.END_OF_STREAM
            "timed out" in text || "timeout" in text -> SourceFailure.Kind.TIMEOUT
            CONNECTION_FAILED_WORDS.any(text::contains) -> SourceFailure.Kind.CONNECTION_FAILED
            source == "startup_stall" || source == "startup_absolute" -> SourceFailure.Kind.TIMEOUT
            else -> SourceFailure.Kind.OTHER
        }
        return SourceFailure(kind = kind)
    }

    private fun retryAfterMs(headers: Map<String, List<String>>): Long? =
        ParallelRangeRetryAfter.parseHeaderMs(
            headers.entries
                .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                ?.value?.firstOrNull()?.trim()
        )

    private const val MAX_CAUSE_DEPTH = 8
    private val CONNECTION_RESET_WORDS = listOf("connection reset", "broken pipe", "connection abort")
    private val END_OF_STREAM_WORDS = listOf(
        "unexpected end of stream", "unexpected end of file", "unexpected eof", "ends prematurely", "short chunk"
    )
    private val CONNECTION_FAILED_WORDS = listOf(
        "connection refused", "unreachable", "failed to resolve", "name resolution"
    )
}
