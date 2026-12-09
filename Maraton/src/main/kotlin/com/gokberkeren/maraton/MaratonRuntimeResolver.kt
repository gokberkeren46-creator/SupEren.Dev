package com.gokberkeren.maraton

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

data class TmdbSeriesRuntime(
    val avgEpisodeMinutes: Int?,
    val totalEpisodes: Int?
)

class MaratonRuntimeResolver {

    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val cache = ConcurrentHashMap<String, TmdbSeriesRuntime>()

    private val tmdbApiKey: String? by lazy {
        try {
            val f = SearchSuggestionApi::class.java.getDeclaredField("TMDB_API_KEY")
            f.isAccessible = true
            (f.get(null) as? String)?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun resolveSeriesRuntime(rawTitle: String): TmdbSeriesRuntime? = withContext(Dispatchers.IO) {
        val cleaned = cleanTitle(rawTitle)
        if (cleaned.length < 2) return@withContext null
        val key = cleaned.lowercase(Locale.ROOT)
        cache[key]?.let { return@withContext it }

        val apiKey = tmdbApiKey ?: return@withContext null
        try {
            val encoded = URLEncoder.encode(cleaned, "UTF-8")
            val searchUrl = "https://api.themoviedb.org/3/search/tv?api_key=$apiKey&query=$encoded&language=tr-TR"
            val searchBody = httpGet(searchUrl) ?: return@withContext null
            val results = JSONObject(searchBody).optJSONArray("results") ?: return@withContext null
            if (results.length() == 0) return@withContext null
            val tvId = results.getJSONObject(0).optInt("id", 0)
            if (tvId <= 0) return@withContext null

            val detailUrl = "https://api.themoviedb.org/3/tv/$tvId?api_key=$apiKey&language=tr-TR"
            val detailBody = httpGet(detailUrl) ?: return@withContext null
            val detail = JSONObject(detailBody)

            val runtimesArr = detail.optJSONArray("episode_run_time")
            var avgMin: Int? = null
            if (runtimesArr != null && runtimesArr.length() > 0) {
                var sum = 0
                var count = 0
                for (i in 0 until runtimesArr.length()) {
                    val v = runtimesArr.optInt(i, 0)
                    if (v in 5..180) {
                        sum += v
                        count++
                    }
                }
                if (count > 0) avgMin = sum / count
            }
            if (avgMin == null) {
                val lastEp = detail.optJSONObject("last_episode_to_air")
                val rt = lastEp?.optInt("runtime", 0) ?: 0
                if (rt in 5..180) avgMin = rt
            }
            val totalEps = detail.optInt("number_of_episodes", 0).takeIf { it > 0 }

            val result = TmdbSeriesRuntime(avgEpisodeMinutes = avgMin, totalEpisodes = totalEps)
            cache[key] = result
            result
        } catch (_: Throwable) {
            null
        }
    }

    private fun httpGet(url: String): String? {
        val req = Request.Builder().url(url).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            return resp.body?.string()
        }
    }

    private fun cleanTitle(rawTitle: String): String {
        var t = rawTitle.trim()
        val noise = listOf(
            Regex("""(?i)\b(\d+\.\s*sezon|sezon\s*\d+|season\s*\d+|\d+\.\s*bölüm|bölüm\s*\d+)\b"""),
            Regex("""(?i)\b(türkçe\s*dublaj|turkce\s*dublaj|tr\s*dublaj|türkçe\s*altyazılı|altyazılı|altyazili|full\s*hd|1080p|720p|4k|izle)\b"""),
            Regex("""\(\s*(?:19|20)\d{2}\s*\)"""),
            Regex("""\[\s*.*?\s*]""")
        )
        for (r in noise) t = r.replace(t, " ")
        return t.replace(Regex("""\s+"""), " ").trim().trim('-', ':', '|', '/')
    }

    fun clear() {
        cache.clear()
    }
}
