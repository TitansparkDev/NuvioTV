package com.nuvio.tv.surpriseme

import com.squareup.moshi.Moshi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiRecommenderTest {

    private val moshi = Moshi.Builder().build()

    @Test
    fun `parses picks and drops malformed or invented ids`() {
        val text = """
            ```json
            [
              {"title": "Arrival", "year": 2016, "imdbId": "tt2543164", "reason": "Because you liked Interstellar."},
              {"title": "No id", "year": 2020, "reason": "x"},
              {"title": "Bad id", "imdbId": "2543164", "reason": "x"},
              {"title": "Arrival again", "imdbId": "TT2543164", "reason": "dup"},
              {"title": "Dune", "imdbId": "tt1160419"}
            ]
            ```
        """.trimIndent()

        val picks = parseGeminiPicks(text, moshi)

        assertEquals(listOf("tt2543164", "tt1160419"), picks.map { it.imdbId })
        assertEquals(2016, picks[0].year)
        assertEquals("Because you liked Interstellar.", picks[0].reason)
        assertEquals("", picks[1].reason)
    }

    @Test
    fun `non json answer yields no picks`() {
        assertTrue(parseGeminiPicks("Sorry, I can't help with that.", moshi).isEmpty())
        assertTrue(parseGeminiPicks("", moshi).isEmpty())
    }

    @Test
    fun `prompt carries taste and exclusions`() {
        val prompt = buildGeminiPrompt(
            kind = SurpriseKind.MOVIE,
            liked = listOf("Interstellar (2014) [film]"),
            avoid = listOf("tt0816692"),
            includeWatched = false
        )
        assertTrue(prompt.contains("Interstellar (2014) [film]"))
        assertTrue(prompt.contains("tt0816692"))
        assertTrue(prompt.contains("Do not suggest anything from that list"))

        val rewatch = buildGeminiPrompt(SurpriseKind.SHOW, emptyList(), emptyList(), includeWatched = true)
        assertFalse(rewatch.contains("Do not suggest anything from that list"))
        assertTrue(rewatch.contains("TV series"))
    }

    @Test
    fun `gemini joins the rotation only when available and is never matched to an addon`() {
        val withGemini = setOf(SurpriseSource.GEMINI, SurpriseSource.BINGE_CAT)
        val firstFour = (0 until 4).map { sourceForPress(it, withGemini) }
        assertEquals(
            listOf(SurpriseSource.GEMINI, SurpriseSource.GEMINI, SurpriseSource.BINGE_CAT, SurpriseSource.BINGE_CAT),
            firstFour
        )

        val addonOnly = setOf(SurpriseSource.SIMKL)
        assertEquals(SurpriseSource.SIMKL, sourceForPress(0, addonOnly))
    }
}
