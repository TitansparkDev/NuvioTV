package com.nuvio.tv.ui.screens.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Test

class ReusedLinkFallbackPolicyTest {
    @Test fun searchesForExpiredOrUnavailableReusedLinksBeforeFirstFrame() {
        listOf(401, 403, 404, 410).forEach { status ->
            assertEquals(true, ReusedLinkFallbackPolicy.shouldSearchAgain(status, false, true, false, false, false))
        }
        assertEquals(true, ReusedLinkFallbackPolicy.shouldSearchAgain(null, true, true, false, false, false))
    }

    @Test fun aConnectionErrorSearchesAndAnUnrelatedFailureDoesNot() {
        fun search(error: SourceFailure) =
            ReusedLinkFallbackPolicy.shouldSearchAgain(error, true, false, false, false)

        assertEquals(true, search(SourceFailure(kind = SourceFailure.Kind.CONNECTION_FAILED)))
        assertEquals(true, search(SourceFailure(kind = SourceFailure.Kind.CONNECTION_RESET)))
        assertEquals(true, search(SourceFailure(httpStatus = 410)))
        assertEquals(false, search(SourceFailure(httpStatus = 503)))
        assertEquals(false, search(SourceFailure(kind = SourceFailure.Kind.OTHER)))
    }

    @Test fun refusesIneligibleOrAlreadyHandledFailures() {
        assertEquals(false, ReusedLinkFallbackPolicy.shouldSearchAgain(null, true, false, false, false, false))
        assertEquals(false, ReusedLinkFallbackPolicy.shouldSearchAgain(null, true, true, true, false, false))
        assertEquals(false, ReusedLinkFallbackPolicy.shouldSearchAgain(null, true, true, false, true, false))
        assertEquals(false, ReusedLinkFallbackPolicy.shouldSearchAgain(null, true, true, false, false, true))
    }
}
