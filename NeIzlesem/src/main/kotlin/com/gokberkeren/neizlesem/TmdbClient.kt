package com.gokberkeren.neizlesem

import com.lagradost.cloudstream3.ui.search.SearchSuggestionApi
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.random.Random

data class TmdbSuggestion(
    val id: Int,
    val title: String,
    val originalTitle: String,
    val isMovie: Boolean,
    val tmdbPercent: Int?,
    val posterUrl: String?,
    val year: String?,
    val overview: String?
)

class TmdbClient {

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val imdbCache = ConcurrentHashMap<String, Double>()
    private val titlePercentCache = ConcurrentHashMap<String, Int>()

    private val resolvedApiKey: String by lazy {
        val fromReflection = try {
            val f = SearchSuggestionApi::class.java.getDeclaredField("TMDB_API_KEY")
            f.isAccessible = true
            (f.get(null) as? String)?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
        fromReflection ?: FALLBACK_CS_TMDB_KEY
    }

    fun discoverCandidates(
        format: MediaFormat,
        category: String,
        minImdb: Double,
        minTmdbPercent: Int,
        yearPeriod: YearPeriod
    ): List<TmdbSuggestion> {
        val key = resolvedApiKey
        val types = when (format) {
            MediaFormat.MOVIE -> listOf(true)
            MediaFormat.SERIES -> listOf(false)
            MediaFormat.ANY -> listOf(true, false).shuffled()
        }

        // Effective TMDB vote_average floor: exact minTmdbPercent/10, or loose pre-filter if only minImdb is set
        val minTmdbVote = when {
            minTmdbPercent > 0 -> minTmdbPercent / 10.0
            minImdb > 0.0 -> (minImdb - 0.6).coerceAtLeast(5.0)
            else -> 0.0
        }

        val isRecentOnly = (yearPeriod.minYear ?: 0) >= 2025
        val allowJapanese = category == "Animasyon"
        val allowedLangs = if (allowJapanese) {
            "en|tr|ja|fr|es|de|it"
        } else {
            "en|tr|es|fr|de|it|pt|da|sv|no|nl|pl"
        }

        val out = ArrayList<TmdbSuggestion>()
        for (isMovie in types) {
            val endpoint = if (isMovie) "movie" else "tv"
            val genreId = if (isMovie) MOVIE_GENRE_IDS[category] else TV_GENRE_IDS[category]
            val maxPage = when {
                isRecentOnly -> 3
                genreId != null || minTmdbPercent >= 75 || minImdb >= 7.5 || yearPeriod != YearPeriod.ANY -> 5
                else -> 10
            }
            val page = Random.nextInt(1, maxPage + 1)
            val minVotes = when {
                isRecentOnly -> 25
                minTmdbPercent >= 75 || minImdb >= 7.5 -> 200
                else -> 80
            }

            val dateField = if (isMovie) "primary_release_date" else "first_air_date"
            val sb = StringBuilder("https://api.themoviedb.org/3/discover/$endpoint")
                .append("?api_key=").append(key)
                .append("&language=tr-TR")
                .append("&sort_by=popularity.desc")
                .append("&include_adult=false")
                .append("&with_original_language=").append(allowedLangs)
                .append("&vote_count.gte=").append(minVotes)
                .append("&page=").append(page)

            if (minTmdbVote > 0.0) {
                sb.append("&vote_average.gte=").append(minTmdbVote)
            }
            if (genreId != null) {
                sb.append("&with_genres=").append(genreId)
            }
            if (yearPeriod.minYear != null) {
                sb.append("&$dateField.gte=${yearPeriod.minYear}-01-01")
            }
            if (yearPeriod.maxYear != null) {
                sb.append("&$dateField.lte=${yearPeriod.maxYear}-12-31")
            }

            fetchDiscoverPage(sb.toString(), isMovie, yearPeriod, allowJapanese, out)
            if (out.size < 6 && page > 1) {
                val page1Url = sb.toString().replace("&page=$page", "&page=1")
                fetchDiscoverPage(page1Url, isMovie, yearPeriod, allowJapanese, out)
            }
        }
        return out.shuffled()
    }

    /**
     * Resolves real IMDb rating (0.0..10.0) for a TMDB item via external_ids -> Cinemeta!
     */
    fun fetchRealImdbRating(tmdbId: Int, isMovie: Boolean): Double? {
        val cacheKey = "${if (isMovie) "m" else "t"}:$tmdbId"
        imdbCache[cacheKey]?.let { return if (it < 0.0) null else it }

        val endpoint = if (isMovie) "movie" else "tv"
        val extUrl = "https://api.themoviedb.org/3/$endpoint/$tmdbId/external_ids?api_key=$resolvedApiKey"
        val imdbId = try {
            http.newCall(Request.Builder().url(extUrl).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) null
                else JSONObject(resp.body?.string().orEmpty()).optString("imdb_id", "").takeIf { it.startsWith("tt") }
            }
        } catch (_: Throwable) {
            null
        }

        if (imdbId == null) {
            imdbCache[cacheKey] = -1.0
            return null
        }

        val cineType = if (isMovie) "movie" else "series"
        val cineUrl = "https://v3-cinemeta.strem.io/meta/$cineType/$imdbId.json"
        val rating = try {
            http.newCall(Request.Builder().url(cineUrl).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) null
                else {
                    val meta = JSONObject(resp.body?.string().orEmpty()).optJSONObject("meta")
                    meta?.optString("imdbRating", "")?.toDoubleOrNull()?.takeIf { it in 0.1..10.0 }
                }
            }
        } catch (_: Throwable) {
            null
        }

        imdbCache[cacheKey] = rating ?: -1.0
        return rating
    }

    /**
     * Looks up TMDB user approval percentage (0..100) by title for fallback pool items.
     */
    fun lookupTmdbPercentByTitle(rawTitle: String, isMovie: Boolean): Int? {
        val clean = rawTitle.replace(Regex("""\(\s*(19|20)\d{2}\s*\)"""), "").trim()
        if (clean.length < 2) return null
        val cacheKey = "${if (isMovie) "m" else "t"}:${clean.lowercase()}"
        titlePercentCache[cacheKey]?.let { return if (it < 0) null else it }

        val endpoint = if (isMovie) "movie" else "tv"
        val enc = URLEncoder.encode(clean, "UTF-8")
        val url = "https://api.themoviedb.org/3/search/$endpoint?api_key=$resolvedApiKey&language=tr-TR&query=$enc&page=1"
        val pct = try {
            http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) null
                else {
                    val first = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results")?.optJSONObject(0)
                    val vote = first?.optDouble("vote_average", 0.0) ?: 0.0
                    if (vote > 0.1) (vote * 10.0).roundToInt().coerceIn(1, 100) else null
                }
            }
        } catch (_: Throwable) {
            null
        }

        titlePercentCache[cacheKey] = pct ?: -1
        return pct
    }

    fun clear() {
        imdbCache.clear()
        titlePercentCache.clear()
    }

    private fun fetchDiscoverPage(
        url: String,
        isMovie: Boolean,
        yearPeriod: YearPeriod,
        allowJapanese: Boolean,
        out: MutableList<TmdbSuggestion>
    ) {
        try {
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val body = resp.body?.string()?.takeIf { it.isNotBlank() } ?: return
                val arr = JSONObject(body).optJSONArray("results") ?: return
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optInt("id", 0)
                    if (id <= 0) continue

                    val origLang = obj.optString("original_language", "").lowercase()
                    if (origLang in BLOCKED_LANGS || (!allowJapanese && origLang == "ja")) continue

                    val countries = obj.optJSONArray("origin_country")
                    if (countries != null) {
                        var blockedCountry = false
                        for (cIdx in 0 until countries.length()) {
                            val cc = countries.optString(cIdx, "").uppercase()
                            if (cc in BLOCKED_COUNTRIES || (!allowJapanese && cc == "JP")) {
                                blockedCountry = true
                                break
                            }
                        }
                        if (blockedCountry) continue
                    }

                    val trTitle = if (isMovie) obj.optString("title") else obj.optString("name")
                    val origTitle = if (isMovie) obj.optString("original_title") else obj.optString("original_name")
                    val primary = trTitle.trim().ifEmpty { origTitle.trim() }
                    if (primary.isEmpty()) continue
                    val vote = obj.optDouble("vote_average", 0.0)
                    val pct = if (vote > 0.1) (vote * 10.0).roundToInt().coerceIn(1, 100) else null
                    val posterPath = obj.optString("poster_path", "").trim()
                    val posterUrl = if (posterPath.startsWith("/")) {
                        "https://image.tmdb.org/t/p/w500$posterPath"
                    } else null
                    val dateStr = if (isMovie) obj.optString("release_date") else obj.optString("first_air_date")
                    val year = dateStr.take(4).takeIf { it.length == 4 && it.all(Char::isDigit) }
                    if (yearPeriod != YearPeriod.ANY && !yearPeriod.matches(year?.toIntOrNull())) continue
                    val overview = obj.optString("overview", "").trim().takeIf { it.isNotEmpty() }

                    out.add(
                        TmdbSuggestion(
                            id = id,
                            title = primary,
                            originalTitle = origTitle.trim().ifEmpty { primary },
                            isMovie = isMovie,
                            tmdbPercent = pct,
                            posterUrl = posterUrl,
                            year = year,
                            overview = overview
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val FALLBACK_CS_TMDB_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"

        private val BLOCKED_LANGS = setOf("ko", "zh", "cn", "th", "hi", "ta", "te", "ml", "kn", "tl", "id", "vi", "ms")
        private val BLOCKED_COUNTRIES = setOf("KR", "CN", "TW", "HK", "TH", "IN", "PH", "ID", "VN", "MY", "PK")

        private val MOVIE_GENRE_IDS = mapOf(
            "Aksiyon" to 28,
            "Komedi" to 35,
            "Korku" to 27,
            "Bilim Kurgu" to 878,
            "Gerilim" to 53,
            "Dram" to 18,
            "Macera" to 12,
            "Animasyon" to 16,
            "Suç" to 80,
            "Romantik" to 10749,
            "Aile" to 10751
        )

        private val TV_GENRE_IDS = mapOf(
            "Aksiyon" to 10759,
            "Komedi" to 35,
            "Korku" to 9648,
            "Bilim Kurgu" to 10765,
            "Gerilim" to 9648,
            "Dram" to 18,
            "Macera" to 10759,
            "Animasyon" to 16,
            "Suç" to 80,
            "Romantik" to 10749,
            "Aile" to 10751
        )
    }
}
