package com.gokberkeren.kendisunucum

import com.lagradost.cloudstream3.ui.search.SearchSuggestionApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class EnrichedTmdbInfo(
    val posterUrl: String?,
    val backdropUrl: String?,
    val year: Int?,
    val overview: String?
)

class TmdbPosterEnricher {

    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val cache = ConcurrentHashMap<String, EnrichedTmdbInfo>()

    private val tmdbApiKey: String by lazy {
        val reflected = try {
            val f = SearchSuggestionApi::class.java.getDeclaredField("TMDB_API_KEY")
            f.isAccessible = true
            (f.get(null) as? String)?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
        reflected ?: FALLBACK_CS_TMDB_KEY
    }

    suspend fun enrich(cleanTitle: String, yearHint: Int?, isSeries: Boolean): EnrichedTmdbInfo? =
        withContext(Dispatchers.IO) {
            val trimmed = cleanTitle.trim()
            if (trimmed.length < 2) return@withContext null
            val key = "${trimmed.lowercase(Locale.ROOT)}|${yearHint ?: 0}|$isSeries"
            cache[key]?.let { return@withContext if (it === EMPTY) null else it }

            val ep = if (isSeries) "tv" else "movie"
            val enc = URLEncoder.encode(trimmed, "UTF-8")

            for (lang in listOf("tr-TR", "en-US")) {
                val url = "https://api.themoviedb.org/3/search/$ep?api_key=$tmdbApiKey&language=$lang&query=$enc&page=1"
                try {
                    http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return@use
                        if (arr.length() == 0) return@use

                        var chosen: JSONObject? = null
                        if (yearHint != null) {
                            for (i in 0 until minOf(arr.length(), 6)) {
                                val o = arr.optJSONObject(i) ?: continue
                                val d = if (isSeries) o.optString("first_air_date") else o.optString("release_date")
                                val y = d.take(4).toIntOrNull()
                                if (y != null && kotlin.math.abs(y - yearHint) <= 1) {
                                    chosen = o
                                    break
                                }
                            }
                        }
                        if (chosen == null) chosen = arr.optJSONObject(0)
                        if (chosen != null) {
                            val posterPath = chosen.optString("poster_path", "").takeIf { it.startsWith("/") }
                            val backdropPath = chosen.optString("backdrop_path", "").takeIf { it.startsWith("/") }
                            val dateStr = if (isSeries) chosen.optString("first_air_date") else chosen.optString("release_date")
                            val yr = dateStr.take(4).toIntOrNull() ?: yearHint
                            val plot = chosen.optString("overview", "").takeIf { it.isNotBlank() }

                            val info = EnrichedTmdbInfo(
                                posterUrl = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" },
                                backdropUrl = backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" },
                                year = yr,
                                overview = plot
                            )
                            cache[key] = info
                            return@withContext info
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            cache[key] = EMPTY
            null
        }

    fun clear() {
        cache.clear()
    }

    companion object {
        private const val FALLBACK_CS_TMDB_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
        private val EMPTY = EnrichedTmdbInfo(null, null, null, null)
    }
}
