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
    val tmdbId: Int?,
    val posterUrl: String?,
    val backdropUrl: String?,
    val year: Int?,
    val overview: String?,
    val rating: Double? = null
)

data class TmdbEpisodeMeta(
    val episodeNumber: Int,
    val name: String?,
    val overview: String?,
    val stillUrl: String?,
    val airDate: String?,
    val runtimeMinutes: Int?
)

class TmdbPosterEnricher {

    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val cache = ConcurrentHashMap<String, EnrichedTmdbInfo>()
    private val seasonEpisodesCache = ConcurrentHashMap<String, Map<Int, TmdbEpisodeMeta>>()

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

    private fun buildCandidateQueries(cleanTitle: String): List<String> {
        val out = LinkedHashSet<String>()
        val withoutParens = cleanTitle.replace(Regex("""\(.*?\)"""), " ").replace(Regex("""\s+"""), " ").trim()
        if (withoutParens.length >= 2) {
            for (sep in listOf(" - ", " / ", " | ", " : ")) {
                if (withoutParens.contains(sep)) {
                    withoutParens.split(sep).map { it.trim() }.filter { it.length >= 2 }.forEach { out.add(it) }
                }
            }
            out.add(withoutParens)
        }
        // Extract parenthetical original title e.g. "Suç Çetesi (Gangster Squad)" -> "Gangster Squad"
        Regex("""\(([^)]{2,60})\)""").findAll(cleanTitle).forEach { m ->
            val inside = m.groupValues[1].trim()
            if (inside.length >= 2 && !(inside.length == 4 && inside.all(Char::isDigit))) {
                out.add(inside)
            }
        }
        out.add(cleanTitle.trim())
        return out.filter { it.length >= 2 }.take(4)
    }

    suspend fun enrich(cleanTitle: String, yearHint: Int?, isSeries: Boolean): EnrichedTmdbInfo? =
        withContext(Dispatchers.IO) {
            val trimmed = cleanTitle.trim()
            if (trimmed.length < 2) return@withContext null
            val key = "${trimmed.lowercase(Locale.ROOT)}|${yearHint ?: 0}|$isSeries"
            cache[key]?.let { return@withContext if (it === EMPTY) null else it }

            val ep = if (isSeries) "tv" else "movie"
            val candidates = buildCandidateQueries(trimmed)

            for (q in candidates) {
                val enc = URLEncoder.encode(q, "UTF-8")
                for (lang in listOf("tr-TR", "en-US")) {
                    val url = "https://api.themoviedb.org/3/search/$ep?api_key=$tmdbApiKey&language=$lang&query=$enc&page=1"
                    try {
                        http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                            if (!resp.isSuccessful) return@use
                            val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return@use
                            if (arr.length() == 0) return@use

                            val normQ = normalizeCompare(q)
                            var chosen: JSONObject? = null
                            var bestScore = Int.MIN_VALUE
                            for (i in 0 until minOf(arr.length(), 10)) {
                                val o = arr.optJSONObject(i) ?: continue
                                var score = (10 - i) * 3
                                val n1 = normalizeCompare(if (isSeries) o.optString("name") else o.optString("title"))
                                val n2 = normalizeCompare(if (isSeries) o.optString("original_name") else o.optString("original_title"))
                                when {
                                    n1 == normQ || n2 == normQ -> score += 120
                                    n1.startsWith(normQ) || n2.startsWith(normQ) -> score += 35
                                    n1.contains(normQ) || n2.contains(normQ) -> score += 15
                                }
                                if (yearHint != null) {
                                    val d = if (isSeries) o.optString("first_air_date") else o.optString("release_date")
                                    val y = d.take(4).toIntOrNull()
                                    if (y != null) {
                                        when {
                                            y == yearHint -> score += 80
                                            kotlin.math.abs(y - yearHint) == 1 -> score += 45
                                            kotlin.math.abs(y - yearHint) > 2 -> score -= 40
                                        }
                                    }
                                }
                                val votes = o.optInt("vote_count", 0)
                                when {
                                    votes >= 2000 -> score += 55
                                    votes >= 500 -> score += 35
                                    votes >= 100 -> score += 20
                                    votes >= 20 -> score += 8
                                }
                                if (o.optDouble("popularity", 0.0) >= 25.0) score += 15
                                if (score > bestScore) {
                                    bestScore = score
                                    chosen = o
                                }
                            }
                            if (chosen == null) chosen = arr.optJSONObject(0)
                            if (chosen != null) {
                                val tmdbId = chosen.optInt("id", 0)
                                var posterPath = chosen.optString("poster_path", "").takeIf { it.startsWith("/") }
                                var backdropPath = chosen.optString("backdrop_path", "").takeIf { it.startsWith("/") }
                                var plot = chosen.optString("overview", "").takeIf { it.isNotBlank() }
                                val dateStr = if (isSeries) chosen.optString("first_air_date") else chosen.optString("release_date")
                                val yr = dateStr.take(4).toIntOrNull() ?: yearHint
                                var voteAvg = chosen.optDouble("vote_average", 0.0).takeIf { it in 0.1..10.0 }

                                // If matched via en-US fallback, try pulling Turkish overview/poster from tr-TR detail
                                if (lang == "en-US" && tmdbId > 0) {
                                    try {
                                        val trUrl = "https://api.themoviedb.org/3/$ep/$tmdbId?api_key=$tmdbApiKey&language=tr-TR"
                                        http.newCall(Request.Builder().url(trUrl).get().build()).execute().use { trResp ->
                                            if (trResp.isSuccessful) {
                                                val trObj = JSONObject(trResp.body?.string().orEmpty())
                                                trObj.optString("overview", "").takeIf { it.isNotBlank() }?.let { plot = it }
                                                trObj.optString("poster_path", "").takeIf { it.startsWith("/") }?.let { posterPath = it }
                                                trObj.optString("backdrop_path", "").takeIf { it.startsWith("/") }?.let { backdropPath = it }
                                                if (voteAvg == null) {
                                                    voteAvg = trObj.optDouble("vote_average", 0.0).takeIf { it in 0.1..10.0 }
                                                }
                                            }
                                        }
                                    } catch (_: Throwable) {}
                                }

                                val info = EnrichedTmdbInfo(
                                    tmdbId = tmdbId.takeIf { it > 0 },
                                    posterUrl = posterPath?.let { "https://image.tmdb.org/t/p/w500$it" },
                                    backdropUrl = backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" },
                                    year = yr,
                                    overview = plot,
                                    rating = voteAvg
                                )
                                cache[key] = info
                                return@withContext info
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }

            cache[key] = EMPTY
            null
        }

    private fun normalizeCompare(s: String): String {
        return s.lowercase(Locale.ROOT)
            .replace('ı', 'i').replace('İ', 'i')
            .replace('ş', 's').replace('ğ', 'g')
            .replace('ü', 'u').replace('ö', 'o').replace('ç', 'c')
            .replace(Regex("""[^a-z0-9]"""), "")
    }

    /**
     * Fetches episode summaries, names, still images, air dates, and runtimes for an entire season
     * in 1 cached TMDB call (tr-TR, with en-US fallback only for episodes missing Turkish overview/name).
     */
    suspend fun fetchSeasonEpisodes(tmdbId: Int, seasonNumber: Int): Map<Int, TmdbEpisodeMeta> =
        withContext(Dispatchers.IO) {
            if (tmdbId <= 0 || seasonNumber < 0) return@withContext emptyMap()
            val cacheKey = "$tmdbId:$seasonNumber"
            seasonEpisodesCache[cacheKey]?.let { return@withContext it }

            val trMap = fetchSeasonEpisodesForLang(tmdbId, seasonNumber, "tr-TR")
            val needsFallback = trMap.isEmpty() || trMap.values.any { it.overview.isNullOrBlank() || it.name.isNullOrBlank() }

            val finalMap = if (needsFallback) {
                val enMap = fetchSeasonEpisodesForLang(tmdbId, seasonNumber, "en-US")
                val merged = LinkedHashMap<Int, TmdbEpisodeMeta>()
                val allEpNums = (trMap.keys + enMap.keys).sorted()
                for (num in allEpNums) {
                    val tr = trMap[num]
                    val en = enMap[num]
                    merged[num] = TmdbEpisodeMeta(
                        episodeNumber = num,
                        name = tr?.name?.takeIf { !isGenericEpisodeName(it) } ?: en?.name ?: tr?.name,
                        overview = tr?.overview?.takeIf { it.isNotBlank() } ?: en?.overview,
                        stillUrl = tr?.stillUrl ?: en?.stillUrl,
                        airDate = tr?.airDate?.takeIf { it.isNotBlank() } ?: en?.airDate,
                        runtimeMinutes = tr?.runtimeMinutes ?: en?.runtimeMinutes
                    )
                }
                merged
            } else {
                trMap
            }

            if (finalMap.isNotEmpty()) {
                seasonEpisodesCache[cacheKey] = finalMap
            }
            finalMap
        }

    private fun fetchSeasonEpisodesForLang(tmdbId: Int, seasonNumber: Int, lang: String): Map<Int, TmdbEpisodeMeta> {
        val url = "https://api.themoviedb.org/3/tv/$tmdbId/season/$seasonNumber?api_key=$tmdbApiKey&language=$lang"
        val out = LinkedHashMap<Int, TmdbEpisodeMeta>()
        try {
            http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return emptyMap()
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("episodes") ?: return emptyMap()
                for (i in 0 until arr.length()) {
                    val ep = arr.optJSONObject(i) ?: continue
                    val num = ep.optInt("episode_number", -1)
                    if (num <= 0) continue
                    val name = ep.optString("name", "").trim().takeIf { it.isNotBlank() }
                    val overview = ep.optString("overview", "").trim().takeIf { it.isNotBlank() }
                    val stillPath = ep.optString("still_path", "").takeIf { it.startsWith("/") }
                    val airDate = ep.optString("air_date", "").trim().takeIf { it.length >= 4 }
                    val runtime = ep.optInt("runtime", 0).takeIf { it in 5..240 }
                    out[num] = TmdbEpisodeMeta(
                        episodeNumber = num,
                        name = name,
                        overview = overview,
                        stillUrl = stillPath?.let { "https://image.tmdb.org/t/p/w500$it" },
                        airDate = airDate,
                        runtimeMinutes = runtime
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun isGenericEpisodeName(name: String): Boolean {
        return Regex("""(?i)^(?:bölüm|episode)\s*\d+$""").matches(name.trim())
    }

    fun clear() {
        cache.clear()
        seasonEpisodesCache.clear()
    }

    companion object {
        private const val FALLBACK_CS_TMDB_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
        private val EMPTY = EnrichedTmdbInfo(null, null, null, null, null)
    }
}
