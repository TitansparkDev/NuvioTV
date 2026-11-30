package com.nuvio.tv.ui.screens.player

/** When a reused link that never showed video is given up for one new source search. */
internal object ReusedLinkFallbackPolicy {
    fun shouldSearchAgain(
        error: SourceFailure,
        fromReusedLink: Boolean,
        firstFrameRendered: Boolean,
        alreadySearched: Boolean,
        torboxRefreshPending: Boolean
    ): Boolean = shouldSearchAgain(
        status = error.httpStatus,
        connectionFailure = error.httpStatus == null && error.kind != SourceFailure.Kind.OTHER,
        fromReusedLink = fromReusedLink,
        firstFrameRendered = firstFrameRendered,
        alreadySearched = alreadySearched,
        torboxRefreshPending = torboxRefreshPending
    )

    internal fun shouldSearchAgain(
        status: Int?, connectionFailure: Boolean, fromReusedLink: Boolean, firstFrameRendered: Boolean,
        alreadySearched: Boolean, torboxRefreshPending: Boolean
    ): Boolean = fromReusedLink && !firstFrameRendered && !alreadySearched && !torboxRefreshPending &&
        (status in setOf(401, 403, 404, 410) || connectionFailure)
}
