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
    val totalEpisodes: Int?,
    val numberOfSeasons: Int?
)

class MaratonRuntimeResolver {

    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val cache = ConcurrentHashMap<String, TmdbSeriesRuntime>()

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

    suspend fun resolveSeriesRuntime(rawTitle: String): TmdbSeriesRuntime? = withContext(Dispatchers.IO) {
        val candidates = buildQueryCandidates(rawTitle)
        if (candidates.isEmpty()) return@withContext null
        val cacheKey = candidates.first().lowercase(Locale.ROOT)
        cache[cacheKey]?.let { return@withContext it }

        try {
            var tvId = 0
            for (q in candidates) {
                for (lang in listOf("tr-TR", "en-US")) {
                    val encoded = URLEncoder.encode(q, "UTF-8")
                    val searchUrl = "https://api.themoviedb.org/3/search/tv?api_key=$tmdbApiKey&query=$encoded&language=$lang"
                    val searchBody = httpGet(searchUrl) ?: continue
                    val results = JSONObject(searchBody).optJSONArray("results")
                    if (results != null && results.length() > 0) {
                        tvId = results.getJSONObject(0).optInt("id", 0)
                        if (tvId > 0) break
                    }
                }
                if (tvId > 0) break
            }
            if (tvId <= 0) return@withContext null

            val detailUrl = "https://api.themoviedb.org/3/tv/$tvId?api_key=$tmdbApiKey&language=tr-TR"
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
            if (avgMin == null) {
                val nextEp = detail.optJSONObject("next_episode_to_air")
                val rt = nextEp?.optInt("runtime", 0) ?: 0
                if (rt in 5..180) avgMin = rt
            }
            val totalEps = detail.optInt("number_of_episodes", 0).takeIf { it > 0 }
            val totalSeasons = detail.optInt("number_of_seasons", 0).takeIf { it > 0 }

            val result = TmdbSeriesRuntime(
                avgEpisodeMinutes = avgMin,
                totalEpisodes = totalEps,
                numberOfSeasons = totalSeasons
            )
            cache[cacheKey] = result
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

    private fun buildQueryCandidates(rawTitle: String): List<String> {
        var t = rawTitle.trim()
        val noise = listOf(
            Regex("""(?i)\b(\d+\.\s*sezon|sezon\s*\d+|season\s*\d+|\d+\.\s*bölüm|bölüm\s*\d+)\b"""),
            Regex("""(?i)\b(türkçe\s*dublaj|turkce\s*dublaj|tr\s*dublaj|türkçe\s*altyazılı|altyazılı|altyazili|full\s*hd|1080p|720p|4k|dizi\s*izle|film\s*izle|hd\s*izle|izle)\b"""),
            Regex("""\(\s*(?:19|20)\d{2}\s*\)"""),
            Regex("""\[\s*.*?\s*]""")
        )
        for (r in noise) t = r.replace(t, " ")
        val cleaned = t.replace(Regex("""\s+"""), " ").trim().trim('-', ':', '|', '/')
        if (cleaned.length < 2) return emptyList()

        val set = LinkedHashSet<String>()
        set.add(cleaned)
        for (sep in listOf(" - ", " / ", " | ", " : ", ": ")) {
            if (cleaned.contains(sep)) {
                cleaned.split(sep).map { it.trim() }.filter { it.length >= 2 }.forEach { set.add(it) }
            }
        }
        val noParens = cleaned.replace(Regex("""\(.*?\)"""), " ").replace(Regex("""\s+"""), " ").trim()
        if (noParens.length >= 2) set.add(noParens)
        return set.toList()
    }

    fun clear() {
        cache.clear()
    }

    companion object {
        private const val FALLBACK_CS_TMDB_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
    }
}
