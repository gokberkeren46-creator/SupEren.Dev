package com.gokberkeren.neizlesem

import com.lagradost.cloudstream3.ui.search.SearchSuggestionApi
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.random.Random

data class TmdbSuggestion(
    val id: Int,
    val title: String,
    val originalTitle: String,
    val isMovie: Boolean,
    val score: Double?,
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

    // R8 in release CloudStream APKs inlines & strips private const fields on SearchSuggestionApi,
    // so keep CloudStream's built-in client read key as an R8-proof fallback!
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

    fun discoverCandidates(format: MediaFormat, category: String, minScore: Double): List<TmdbSuggestion> {
        val key = resolvedApiKey
        val types = when (format) {
            MediaFormat.MOVIE -> listOf(true)
            MediaFormat.SERIES -> listOf(false)
            MediaFormat.ANY -> listOf(true, false).shuffled()
        }

        val out = ArrayList<TmdbSuggestion>()
        for (isMovie in types) {
            val endpoint = if (isMovie) "movie" else "tv"
            val genreId = if (isMovie) MOVIE_GENRE_IDS[category] else TV_GENRE_IDS[category]
            val maxPage = if (genreId != null || minScore >= 7.5) 5 else 10
            val page = Random.nextInt(1, maxPage + 1)
            val minVotes = if (minScore >= 7.5) 200 else 80

            val sb = StringBuilder("https://api.themoviedb.org/3/discover/$endpoint")
                .append("?api_key=").append(key)
                .append("&language=tr-TR")
                .append("&sort_by=popularity.desc")
                .append("&include_adult=false")
                .append("&vote_count.gte=").append(minVotes)
                .append("&page=").append(page)

            if (minScore > 0.0) {
                sb.append("&vote_average.gte=").append(minScore)
            }
            if (genreId != null) {
                sb.append("&with_genres=").append(genreId)
            }

            fetchDiscoverPage(sb.toString(), isMovie, out)
            if (out.size < 6 && page > 1) {
                val page1Url = sb.toString().replace("&page=$page", "&page=1")
                fetchDiscoverPage(page1Url, isMovie, out)
            }
        }
        return out.shuffled()
    }

    private fun fetchDiscoverPage(url: String, isMovie: Boolean, out: MutableList<TmdbSuggestion>) {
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
                    val trTitle = if (isMovie) obj.optString("title") else obj.optString("name")
                    val origTitle = if (isMovie) obj.optString("original_title") else obj.optString("original_name")
                    val primary = trTitle.trim().ifEmpty { origTitle.trim() }
                    if (primary.isEmpty()) continue
                    val vote = obj.optDouble("vote_average", 0.0).takeIf { it > 0.1 }
                    val posterPath = obj.optString("poster_path", "").trim()
                    val posterUrl = if (posterPath.startsWith("/")) {
                        "https://image.tmdb.org/t/p/w500$posterPath"
                    } else null
                    val dateStr = if (isMovie) obj.optString("release_date") else obj.optString("first_air_date")
                    val year = dateStr.take(4).takeIf { it.length == 4 && it.all(Char::isDigit) }
                    val overview = obj.optString("overview", "").trim().takeIf { it.isNotEmpty() }

                    out.add(
                        TmdbSuggestion(
                            id = id,
                            title = primary,
                            originalTitle = origTitle.trim().ifEmpty { primary },
                            isMovie = isMovie,
                            score = vote,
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
