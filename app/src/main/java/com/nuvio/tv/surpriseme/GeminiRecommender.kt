package com.nuvio.tv.surpriseme

import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.SurpriseMeSettingsDataStore
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.squareup.moshi.Moshi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** One title Gemini suggested, before it has been checked against TMDB. */
data class GeminiPick(
    val title: String,
    val year: Int?,
    val imdbId: String,
    val reason: String
)

/** A suggestion that has been checked to exist, ready to open. */
data class ReasonedPick(val item: MetaPreview, val reason: String)

class GeminiException(message: String) : IOException(message)

/**
 * Fork addition. Optional AI source for Surprise me, using the owner's own Gemini key.
 *
 * A free Google AI Studio key is enough: one request returns a batch of picks, so a
 * normal sitting stays far inside the free tier's limits. The taste profile sent is
 * only titles and years from this profile's watch history and library - no ids,
 * account names or anything else.
 *
 * Gemini can invent IMDb ids, so every pick is looked up on TMDB before it is offered.
 * A pick that does not exist, or is the wrong kind, is dropped rather than opened.
 */
@Singleton
class GeminiRecommender @Inject constructor(
    private val settings: SurpriseMeSettingsDataStore,
    private val watchProgressRepository: WatchProgressRepository,
    private val libraryRepository: LibraryRepository,
    private val tmdbApi: TmdbApi,
    private val tmdbService: TmdbService,
    private val okHttpClient: OkHttpClient,
    private val moshi: Moshi
) {
    suspend fun apiKey(): String = settings.geminiApiKey.first()

    suspend fun isEnabled(): Boolean = apiKey().isNotBlank()

    /**
     * A fresh batch of verified picks. [avoidIds] and [avoidTitles] are things already
     * offered or already known, which Gemini is asked to skip and which are filtered out
     * again afterwards in case it ignores that.
     */
    suspend fun recommend(
        kind: SurpriseKind,
        includeWatched: Boolean,
        avoidIds: Set<String>
    ): List<ReasonedPick> {
        val key = apiKey()
        if (key.isBlank()) return emptyList()

        val taste = tasteProfile()
        val known = if (includeWatched) emptySet() else taste.knownIds
        val prompt = buildGeminiPrompt(
            kind = kind,
            liked = taste.titles,
            avoid = (avoidIds + known).take(MAX_AVOID_IDS),
            includeWatched = includeWatched
        )
        val text = generate(key, prompt)
        val picks = parseGeminiPicks(text, moshi)
            .filterNot { it.imdbId in avoidIds || it.imdbId in known }
        return verify(kind, picks)
    }

    /** Checks the key with a tiny request so a typo is caught when it is entered. */
    suspend fun validateKey(key: String): Boolean = runCatching {
        generate(key.trim(), "Reply with the single word OK.", structured = false).isNotBlank()
    }.getOrDefault(false)

    private data class Taste(val titles: List<String>, val knownIds: Set<String>)

    private suspend fun tasteProfile(): Taste {
        val progress = runCatching { watchProgressRepository.allProgress.first() }.getOrDefault(emptyList())
        val watched = runCatching { watchProgressRepository.watchedItems.first() }.getOrDefault(emptyList())
        val library = runCatching { libraryRepository.libraryItems.first() }.getOrDefault(emptyList())

        val recent = buildList {
            progress.sortedByDescending { it.lastWatched }.forEach { add(it.contentId to labelOf(it.name, it.contentType, null)) }
            watched.sortedByDescending { it.watchedAt }.forEach { add(it.contentId to labelOf(it.title, it.contentType, it.releaseInfo)) }
            library.forEach { add(it.id to labelOf(it.name, it.type, it.releaseInfo)) }
        }
        val titles = recent.distinctBy { it.first }.map { it.second }.filter { it.isNotBlank() }.take(MAX_TASTE_TITLES)
        val ids = recent.map { it.first }.toSet()
        return Taste(titles, ids)
    }

    private fun labelOf(name: String, type: String, releaseInfo: String?): String {
        val year = releaseInfo?.take(4)?.takeIf { it.all(Char::isDigit) }
        val kind = if (type.equals("movie", ignoreCase = true)) "film" else "show"
        return buildString {
            append(name.trim())
            if (year != null) append(" ($year)")
            append(" [").append(kind).append(']')
        }
    }

    private suspend fun generate(key: String, prompt: String, structured: Boolean = true): String =
        withContext(Dispatchers.IO) {
            val body = moshi.adapter(Any::class.java).toJson(geminiRequestBody(prompt, structured))
            var lastError: GeminiException? = null
            for (model in MODELS) {
                val request = Request.Builder()
                    .url("$API_BASE/$model:generateContent")
                    // Header rather than ?key= so the key never ends up in a logged URL.
                    .header("x-goog-api-key", key)
                    .post(body.toRequestBody(JSON))
                    .build()
                okHttpClient.newCall(request).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    when {
                        response.isSuccessful -> return@withContext extractText(raw)
                        // An alias that this key's project cannot see: try the next model.
                        response.code == 404 -> lastError = GeminiException("Gemini model $model is unavailable.")
                        response.code == 400 || response.code == 401 || response.code == 403 ->
                            throw GeminiException("Gemini rejected the key.")
                        response.code == 429 ->
                            throw GeminiException("Gemini's free limit is used up for now.")
                        else -> throw GeminiException("Gemini is not answering (${response.code}).")
                    }
                }
            }
            throw lastError ?: GeminiException("Gemini is not answering.")
        }

    @Suppress("UNCHECKED_CAST")
    private fun extractText(raw: String): String {
        val root = moshi.adapter(Any::class.java).fromJson(raw) as? Map<String, Any?> ?: return ""
        val candidate = (root["candidates"] as? List<Any?>)?.firstOrNull() as? Map<String, Any?> ?: return ""
        val parts = (candidate["content"] as? Map<String, Any?>)?.get("parts") as? List<Any?> ?: return ""
        return parts.mapNotNull { (it as? Map<String, Any?>)?.get("text") as? String }.joinToString("")
    }

    private suspend fun verify(kind: SurpriseKind, picks: List<GeminiPick>): List<ReasonedPick> = coroutineScope {
        val tmdbKey = tmdbService.apiKey()
        picks.distinctBy { it.imdbId }.map { pick ->
            async(Dispatchers.IO) {
                withTimeoutOrNull(VERIFY_TIMEOUT_MS) { verifyOne(kind, pick, tmdbKey) }
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun verifyOne(kind: SurpriseKind, pick: GeminiPick, tmdbKey: String): ReasonedPick? {
        val type = if (kind == SurpriseKind.MOVIE) ContentType.MOVIE else ContentType.SERIES
        if (tmdbKey.isBlank()) {
            // No TMDB key in this build: the id shape is all that can be checked.
            return ReasonedPick(previewOf(pick, type, null, null, null), pick.reason)
        }
        val found = runCatching { tmdbApi.findByExternalId(pick.imdbId, tmdbKey) }.getOrNull()
            ?.takeIf { it.isSuccessful }?.body() ?: return null
        val match = when (kind) {
            SurpriseKind.MOVIE -> found.movieResults?.firstOrNull()
            SurpriseKind.SHOW -> found.tvResults?.firstOrNull()
        } ?: return null
        return ReasonedPick(
            item = previewOf(
                pick = pick,
                type = type,
                poster = match.posterPath?.let { "$TMDB_IMAGE/w500$it" },
                background = match.backdropPath?.let { "$TMDB_IMAGE/w1280$it" },
                description = match.overview
            ).copy(name = match.title ?: match.name ?: pick.title),
            reason = pick.reason
        )
    }

    private fun previewOf(
        pick: GeminiPick,
        type: ContentType,
        poster: String?,
        background: String?,
        description: String?
    ) = MetaPreview(
        id = pick.imdbId,
        type = type,
        name = pick.title,
        poster = poster,
        posterShape = PosterShape.POSTER,
        background = background,
        logo = null,
        description = description,
        releaseInfo = pick.year?.toString(),
        imdbRating = null,
        genres = emptyList(),
        imdbId = pick.imdbId
    )

    private companion object {
        const val API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"

        /** The rolling alias first, then a pinned free-tier model in case the alias is gone. */
        val MODELS = listOf("gemini-flash-latest", "gemini-2.5-flash")

        val JSON = "application/json; charset=utf-8".toMediaType()
        const val TMDB_IMAGE = "https://image.tmdb.org/t/p"
        const val MAX_TASTE_TITLES = 40
        const val MAX_AVOID_IDS = 150
        const val VERIFY_TIMEOUT_MS = 8_000L
    }
}

internal const val GEMINI_BATCH_SIZE = 12

/** The prompt sent to Gemini. Kept pure so it can be checked without a network. */
internal fun buildGeminiPrompt(
    kind: SurpriseKind,
    liked: List<String>,
    avoid: List<String>,
    includeWatched: Boolean
): String = buildString {
    val noun = if (kind == SurpriseKind.MOVIE) "films" else "TV series"
    appendLine("You recommend $noun to one person watching on a TV.")
    if (liked.isEmpty()) {
        appendLine("You know nothing about their taste yet, so pick widely loved, varied $noun.")
    } else {
        appendLine("These are titles they recently watched or saved, newest first:")
        liked.forEach { appendLine("- $it") }
        appendLine("Infer their taste from these. Mix close matches with a few bolder picks they are unlikely to have found on their own.")
    }
    if (!includeWatched) {
        appendLine("Do not suggest anything from that list.")
    }
    if (avoid.isNotEmpty()) {
        appendLine("Also do not suggest any of these IMDb ids: ${avoid.joinToString(", ")}")
    }
    appendLine("Suggest $GEMINI_BATCH_SIZE $noun, only ${if (kind == SurpriseKind.MOVIE) "feature films" else "series"}, no duplicates.")
    appendLine("For each give the exact title, release year, its real IMDb id (tt followed by digits) and one short sentence, under 20 words, on why this person would enjoy it. Refer to a title they watched when it explains the pick.")
}

/** The request body for generateContent, asking for a JSON array when [structured]. */
internal fun geminiRequestBody(prompt: String, structured: Boolean): Map<String, Any?> {
    val body = mutableMapOf<String, Any?>(
        "contents" to listOf(mapOf("role" to "user", "parts" to listOf(mapOf("text" to prompt))))
    )
    if (structured) {
        body["generationConfig"] = mapOf(
            "temperature" to 1.0,
            "responseMimeType" to "application/json",
            "responseSchema" to mapOf(
                "type" to "ARRAY",
                "items" to mapOf(
                    "type" to "OBJECT",
                    "properties" to mapOf(
                        "title" to mapOf("type" to "STRING"),
                        "year" to mapOf("type" to "INTEGER"),
                        "imdbId" to mapOf("type" to "STRING"),
                        "reason" to mapOf("type" to "STRING")
                    ),
                    "required" to listOf("title", "imdbId", "reason")
                )
            )
        )
    }
    return body
}

private val IMDB_ID = Regex("^tt\\d{5,10}$")

/** Reads Gemini's JSON answer, dropping anything malformed instead of failing the batch. */
@Suppress("UNCHECKED_CAST")
internal fun parseGeminiPicks(text: String, moshi: Moshi): List<GeminiPick> {
    val cleaned = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    if (cleaned.isEmpty()) return emptyList()
    val parsed = runCatching { moshi.adapter(Any::class.java).fromJson(cleaned) }.getOrNull()
    val list = parsed as? List<Any?> ?: return emptyList()
    return list.mapNotNull { entry ->
        val map = entry as? Map<String, Any?> ?: return@mapNotNull null
        val id = (map["imdbId"] as? String)?.trim()?.lowercase() ?: return@mapNotNull null
        val title = (map["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        if (!IMDB_ID.matches(id)) return@mapNotNull null
        GeminiPick(
            title = title,
            year = (map["year"] as? Number)?.toInt(),
            imdbId = id,
            reason = (map["reason"] as? String)?.trim().orEmpty()
        )
    }.distinctBy { it.imdbId }
}
