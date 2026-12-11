package com.nuvio.tv.core.debrid

import com.nuvio.tv.domain.model.DebridSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebridProvidersTest {
    @Test
    fun `configured services include every connected account`() {
        val settings = DebridSettings(
            enabled = true,
            torboxApiKey = "tb",
            realDebridApiKey = "rd"
        )

        val services = DebridProviders.configuredServices(settings)

        assertEquals(listOf(DebridProviders.Torbox, DebridProviders.RealDebrid), services.map { it.provider })
        assertTrue(DebridProviders.isVisible(DebridProviders.TORBOX_ID))
        assertTrue(DebridProviders.isVisible(DebridProviders.REAL_DEBRID_ID))
    }

    @Test
    fun `local torrent accounts start with the preferred one`() {
        val settings = DebridSettings(
            enabled = true,
            torboxApiKey = "tb",
            realDebridApiKey = "rd",
            preferredResolverProviderId = DebridProviders.REAL_DEBRID_ID
        )

        val services = DebridProviders.localTorrentServices(settings)

        assertEquals(
            listOf(DebridProviders.REAL_DEBRID_ID, DebridProviders.TORBOX_ID),
            services.map { it.provider.id }
        )
        assertFalse(DebridProviders.isVisible("alldebrid"))
    }
}
