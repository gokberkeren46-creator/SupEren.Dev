package com.gokberkeren.detayplus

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
import kotlin.math.abs
import kotlin.math.roundToInt

data class RichDetailMeta(
    val tmdbId: Int,
    val isSeries: Boolean,
    val imdbScore: Double?,
    val tmdbPercent: Int?,
    val releaseDateLabel: String?, // e.g. "16 Tem 2010"
    val durationLabel: String?     // e.g. "2s 18dk" or "5 Sezon"
) {
    fun hasAnyData(): Boolean =
        imdbScore != null || tmdbPercent != null || !releaseDateLabel.isNullOrBlank() || !durationLabel.isNullOrBlank()
}

class DetayMetaEngine {

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val cache = ConcurrentHashMap<String, RichDetailMeta>()
    // Key: "tmdbId:season" -> Map<episodeNumber, "20 Oca 2008">
    private val seasonDatesCache = ConcurrentHashMap<String, Map<Int, String>>()

    private val tmdbApiKey: String by lazy {
        val fromReflection = try {
            val f = SearchSuggestionApi::class.java.getDeclaredField("TMDB_API_KEY")
            f.isAccessible = true
            (f.get(null) as? String)?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
        fromReflection ?: FALLBACK_CS_TMDB_KEY
    }

    fun formatTurkishDate(isoDate: String?): String? {
        val raw = isoDate?.trim().orEmpty()
        if (raw.length < 4) return null
        val parts = raw.split("-")
        if (parts.size == 3) {
            val year = parts[0].toIntOrNull()
            val month = parts[1].toIntOrNull()
            val day = parts[2].toIntOrNull()
            if (year != null && month != null && month in 1..12 && day != null && day in 1..31) {
                return "$day ${TR_MONTHS[month - 1]} $year"
            }
        }
        return raw.take(4).takeIf { it.length == 4 && it.all(Char::isDigit) }
    }

    fun cleanTitle(rawTitle: String): Pair<String, Int?> {
        val yearInParens = Regex("""\(\s*((?:19|20)\d{2})\s*\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
        var t = rawTitle.trim()
        val noisePatterns = listOf(
            Regex("""(?i)\b(\d+\.\s*sezon|sezon\s*\d+|season\s*\d+|\d+\.\s*bölüm|bölüm\s*\d+)\b"""),
            Regex("""(?i)\b(türkçe\s*dublaj|turkce\s*dublaj|tr\s*dublaj|türkçe\s*altyazılı|altyazılı|altyazili|full\s*hd|1080p|720p|4k|hd\s*izle|film\s*izle|dizi\s*izle|izle)\b"""),
            Regex("""\(\s*(?:19|20)\d{2}\s*\)"""),
            Regex("""\[\s*.*?\s*]""")
        )
        for (p in noisePatterns) {
            t = p.replace(t, " ")
        }
        val cleaned = t.replace(Regex("""\s+"""), " ").trim().trim('-', ':', '|', '/')
        return cleaned to yearInParens
    }

    private fun buildSearchQueries(cleaned: String): List<String> {
        val out = LinkedHashSet<String>()
        out.add(cleaned)
        for (sep in listOf(" - ", " / ", " | ", " : ", ": ")) {
            if (cleaned.contains(sep)) {
                cleaned.split(sep).map { it.trim() }.filter { it.length >= 2 }.forEach { out.add(it) }
            }
        }
        return out.toList()
    }

    suspend fun resolveMeta(rawTitle: String, yearHint: String?, isSeriesHint: Boolean?): RichDetailMeta? =
        withContext(Dispatchers.IO) {
            val (cleaned, parsedYear) = cleanTitle(rawTitle)
            if (cleaned.length < 2) return@withContext null

            val targetYear = yearHint?.trim()?.take(4)?.toIntOrNull() ?: parsedYear
            val cacheKey = "${cleaned.lowercase(Locale.ROOT)}|${targetYear ?: 0}|${isSeriesHint ?: "any"}"
            cache[cacheKey]?.let { return@withContext if (it === EMPTY_META) null else it }

            val endpointOrder = when (isSeriesHint) {
                true -> listOf("tv", "movie")
                false -> listOf("movie", "tv")
                null -> listOf("movie", "tv")
            }

            val queries = buildSearchQueries(cleaned)
            var resolved: RichDetailMeta? = null

            outer@ for (q in queries) {
                for (ep in endpointOrder) {
                    val tmdbId = searchBestTmdbId(q, targetYear, isSeries = (ep == "tv"))
                    if (tmdbId != null) {
                        resolved = fetchDetailsAndImdb(tmdbId, isSeries = (ep == "tv"))
                        if (resolved != null && resolved.hasAnyData()) break@outer
                    }
                }
            }

            cache[cacheKey] = resolved ?: EMPTY_META
            resolved
        }

    /**
     * Fetches exact air dates (`"20 Oca 2008"`) for all episodes of a season in ONE HTTP call.
     */
    suspend fun fetchSeasonAirDates(tmdbId: Int, seasonNumber: Int): Map<Int, String> =
        withContext(Dispatchers.IO) {
            if (tmdbId <= 0 || seasonNumber < 0) return@withContext emptyMap()
            val key = "$tmdbId:$seasonNumber"
            seasonDatesCache[key]?.let { return@withContext it }

            val url = "https://api.themoviedb.org/3/tv/$tmdbId/season/$seasonNumber?api_key=$tmdbApiKey&language=tr-TR"
            val result = HashMap<Int, String>()
            try {
                http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val episodes = JSONObject(resp.body?.string().orEmpty()).optJSONArray("episodes")
                        if (episodes != null) {
                            for (i in 0 until episodes.length()) {
                                val epObj = episodes.optJSONObject(i) ?: continue
                                val epNum = epObj.optInt("episode_number", -1)
                                val formatted = formatTurkishDate(epObj.optString("air_date", ""))
                                if (epNum > 0 && !formatted.isNullOrBlank()) {
                                    result[epNum] = formatted
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }

            seasonDatesCache[key] = result
            result
        }

    private fun searchBestTmdbId(title: String, targetYear: Int?, isSeries: Boolean): Int? {
        return try {
            val ep = if (isSeries) "tv" else "movie"
            val enc = URLEncoder.encode(title, "UTF-8")
            val sb = StringBuilder("https://api.themoviedb.org/3/search/$ep")
                .append("?api_key=").append(tmdbApiKey)
                .append("&language=tr-TR")
                .append("&query=").append(enc)
                .append("&page=1")

            http.newCall(Request.Builder().url(sb.toString()).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return null
                if (arr.length() == 0) return null

                if (targetYear != null) {
                    for (i in 0 until minOf(arr.length(), 6)) {
                        val o = arr.optJSONObject(i) ?: continue
                        val dateStr = if (isSeries) o.optString("first_air_date") else o.optString("release_date")
                        val y = dateStr.take(4).toIntOrNull()
                        if (y != null && abs(y - targetYear) <= 1) {
                            return o.optInt("id", 0).takeIf { it > 0 }
                        }
                    }
                }
                arr.optJSONObject(0)?.optInt("id", 0)?.takeIf { it > 0 }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun fetchDetailsAndImdb(tmdbId: Int, isSeries: Boolean): RichDetailMeta? {
        val ep = if (isSeries) "tv" else "movie"
        val url = "https://api.themoviedb.org/3/$ep/$tmdbId?api_key=$tmdbApiKey&language=tr-TR&append_to_response=external_ids"

        var tmdbPercent: Int? = null
        var releaseDateLabel: String? = null
        var durationStr: String? = null
        var imdbId: String? = null

        try {
            http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string().orEmpty())

                val vote = obj.optDouble("vote_average", 0.0)
                if (vote > 0.1) {
                    tmdbPercent = (vote * 10.0).roundToInt().coerceIn(1, 100)
                }

                val rawDate = if (isSeries) obj.optString("first_air_date") else obj.optString("release_date")
                releaseDateLabel = formatTurkishDate(rawDate)

                if (isSeries) {
                    val seasons = obj.optInt("number_of_seasons", 0)
                    if (seasons > 0) {
                        durationStr = "$seasons Sezon"
                    }
                } else {
                    val runtime = obj.optInt("runtime", 0)
                    if (runtime > 0) {
                        val h = runtime / 60
                        val m = runtime % 60
                        durationStr = when {
                            h > 0 && m > 0 -> "${h}s ${m}dk"
                            h > 0 -> "${h} saat"
                            else -> "$m dk"
                        }
                    }
                }

                imdbId = obj.optJSONObject("external_ids")
                    ?.optString("imdb_id", "")
                    ?.takeIf { it.startsWith("tt") }
            }
        } catch (_: Throwable) {
            return null
        }

        val imdbScore = if (imdbId != null) fetchCinemetaImdb(imdbId!!, isSeries) else null
        return RichDetailMeta(
            tmdbId = tmdbId,
            isSeries = isSeries,
            imdbScore = imdbScore,
            tmdbPercent = tmdbPercent,
            releaseDateLabel = releaseDateLabel,
            durationLabel = durationStr
        )
    }

    private fun fetchCinemetaImdb(imdbId: String, isSeries: Boolean): Double? {
        val cineType = if (isSeries) "series" else "movie"
        val url = "https://v3-cinemeta.strem.io/meta/$cineType/$imdbId.json"
        return try {
            http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val meta = JSONObject(resp.body?.string().orEmpty()).optJSONObject("meta")
                meta?.optString("imdbRating", "")?.toDoubleOrNull()?.takeIf { it in 0.1..10.0 }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun clear() {
        cache.clear()
        seasonDatesCache.clear()
    }

    companion object {
        private const val FALLBACK_CS_TMDB_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
        private val TR_MONTHS = arrayOf("Oca", "Şub", "Mar", "Nis", "May", "Haz", "Tem", "Ağu", "Eyl", "Eki", "Kas", "Ara")
        private val EMPTY_META = RichDetailMeta(0, false, null, null, null, null)
    }
}
