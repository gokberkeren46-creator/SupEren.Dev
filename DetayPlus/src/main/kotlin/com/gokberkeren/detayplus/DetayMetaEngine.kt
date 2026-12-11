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
    val imdbId: String?,
    val imdbScore: Double?,
    val tmdbPercent: Int?,
    val releaseDateLabel: String?, // e.g. "16 Tem 2010"
    val durationLabel: String?     // e.g. "2s 18dk" or "5 Sezon"
) {
    fun hasAnyData(): Boolean =
        imdbScore != null || tmdbPercent != null || !releaseDateLabel.isNullOrBlank() || !durationLabel.isNullOrBlank()
}

private data class CachedMetaEntry(
    val meta: RichDetailMeta?,
    val expiresAtMs: Long
)

class DetayMetaEngine {

    private val tmdbHttp = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val imdbHttp = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val cache = ConcurrentHashMap<String, CachedMetaEntry>()
    private val imdbScoreCache = ConcurrentHashMap<String, Double>()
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
            Regex("""(?i)\b(türkçe\s*dublaj|turkce\s*dublaj|tr\s*dublaj|türkçe\s*altyazılı|altyazılı|altyazili|full\s*hd|1080p|720p|4k|hd\s*izle|film\s*izle|dizi\s*izle|izle|yerli\s*dizi|yabancı\s*dizi)\b"""),
            Regex("""\(\s*(?:19|20)\d{2}\s*\)"""),
            Regex("""\[\s*.*?\s*]""")
        )
        for (p in noisePatterns) {
            t = p.replace(t, " ")
        }
        val cleaned = t.replace(Regex("""\s+"""), " ").trim().trim('-', ':', '|', '/', '•')
        return cleaned to yearInParens
    }

    private fun buildSearchQueries(cleaned: String): List<String> {
        val out = LinkedHashSet<String>()
        out.add(cleaned)
        // Extract parenthetical original title e.g. "Esaretin Bedeli (The Shawshank Redemption)"
        Regex("""\(([^)]{2,60})\)""").findAll(cleaned).forEach { m ->
            val inside = m.groupValues[1].trim()
            if (inside.length >= 2 && inside.none { it.isDigit() && inside.length == 4 }) {
                out.add(inside)
            }
        }
        val withoutParens = cleaned.replace(Regex("""\(.*?\)"""), " ").replace(Regex("""\s+"""), " ").trim()
        if (withoutParens.length >= 2) out.add(withoutParens)

        for (sep in listOf(" - ", " / ", " | ", " : ", ": ", " – ")) {
            if (withoutParens.contains(sep)) {
                withoutParens.split(sep).map { it.trim() }.filter { it.length >= 2 }.forEach { out.add(it) }
            }
        }
        return out.take(4)
    }

    /**
     * Stage 1: Fast TMDB resolution (~250-400ms). NEVER waits on slow Cinemeta so badges render immediately!
     */
    suspend fun resolveFastMeta(
        rawTitle: String,
        yearHint: String?,
        isSeriesHint: Boolean?,
        directImdbId: String? = null
    ): RichDetailMeta? = withContext(Dispatchers.IO) {
        val (cleaned, parsedYear) = cleanTitle(rawTitle)
        if (cleaned.length < 2 && directImdbId.isNullOrBlank()) return@withContext null

        val targetYear = yearHint?.trim()?.take(4)?.toIntOrNull() ?: parsedYear
        val cacheKey = "${directImdbId.orEmpty()}|${cleaned.lowercase(Locale.ROOT)}|${targetYear ?: 0}|${isSeriesHint ?: "any"}"

        val now = System.currentTimeMillis()
        cache[cacheKey]?.let { entry ->
            if (now < entry.expiresAtMs) {
                val m = entry.meta ?: return@withContext null
                val cachedImdb = m.imdbId?.let { imdbScoreCache[it] }
                return@withContext if (cachedImdb != null && m.imdbScore == null) m.copy(imdbScore = cachedImdb) else m
            } else {
                cache.remove(cacheKey)
            }
        }

        var resolved: RichDetailMeta? = null

        // 1) Exact match via direct IMDb ID from CloudStream ViewModel / LoadResponse!
        if (!directImdbId.isNullOrBlank() && directImdbId.startsWith("tt")) {
            val found = findTmdbByImdbId(directImdbId, isSeriesHint)
            if (found != null) {
                resolved = fetchTmdbDetailsFast(found.first, isSeries = found.second, knownImdbId = directImdbId)
            }
        }

        // 2) Multi-language title search fallback (tr-TR then en-US)
        if (resolved == null || !resolved.hasAnyData()) {
            val endpointOrder = when (isSeriesHint) {
                true -> listOf("tv", "movie")
                false -> listOf("movie", "tv")
                null -> listOf("tv", "movie")
            }
            val queries = buildSearchQueries(cleaned)

            outer@ for (q in queries) {
                for (ep in endpointOrder) {
                    val tmdbId = searchBestTmdbId(q, targetYear, isSeries = (ep == "tv"), lang = "tr-TR")
                        ?: searchBestTmdbId(q, targetYear, isSeries = (ep == "tv"), lang = "en-US")
                    if (tmdbId != null) {
                        val candidate = fetchTmdbDetailsFast(tmdbId, isSeries = (ep == "tv"), knownImdbId = directImdbId)
                        if (candidate != null && candidate.hasAnyData()) {
                            resolved = candidate
                            break@outer
                        }
                    }
                }
            }
        }

        if (resolved != null && resolved.hasAnyData()) {
            val cachedImdb = resolved.imdbId?.let { imdbScoreCache[it] }
            val finalMeta = if (cachedImdb != null) resolved.copy(imdbScore = cachedImdb) else resolved
            cache[cacheKey] = CachedMetaEntry(finalMeta, Long.MAX_VALUE)
            return@withContext finalMeta
        }

        // Only short-TTL negative cache when isSeriesHint was actually determined (avoid caching early layout states!)
        if (isSeriesHint != null) {
            cache[cacheKey] = CachedMetaEntry(null, now + 25_000L)
        }
        null
    }

    /**
     * Stage 2: Non-blocking IMDb rating lookup (Cinemeta). Cached separately per imdbId.
     */
    suspend fun fetchImdbScoreOnly(imdbId: String?, isSeries: Boolean): Double? = withContext(Dispatchers.IO) {
        val id = imdbId?.trim()?.takeIf { it.startsWith("tt") } ?: return@withContext null
        imdbScoreCache[id]?.let { return@withContext it }

        val types = if (isSeries) listOf("series", "movie") else listOf("movie", "series")
        for (cineType in types) {
            val url = "https://v3-cinemeta.strem.io/meta/$cineType/$id.json"
            val score = try {
                imdbHttp.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else {
                        val meta = JSONObject(resp.body?.string().orEmpty()).optJSONObject("meta")
                        meta?.optString("imdbRating", "")?.toDoubleOrNull()?.takeIf { it in 0.1..10.0 }
                    }
                }
            } catch (_: Throwable) {
                null
            }
            if (score != null) {
                imdbScoreCache[id] = score
                return@withContext score
            }
        }
        null
    }

    private fun findTmdbByImdbId(imdbId: String, isSeriesHint: Boolean?): Pair<Int, Boolean>? {
        return try {
            val url = "https://api.themoviedb.org/3/find/$imdbId?api_key=$tmdbApiKey&external_source=imdb_id&language=tr-TR"
            tmdbHttp.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string().orEmpty())
                val tvArr = obj.optJSONArray("tv_results")
                val mvArr = obj.optJSONArray("movie_results")
                val tvId = if (tvArr != null && tvArr.length() > 0) tvArr.getJSONObject(0).optInt("id", 0) else 0
                val mvId = if (mvArr != null && mvArr.length() > 0) mvArr.getJSONObject(0).optInt("id", 0) else 0
                when {
                    isSeriesHint == true && tvId > 0 -> tvId to true
                    isSeriesHint == false && mvId > 0 -> mvId to false
                    tvId > 0 -> tvId to true
                    mvId > 0 -> mvId to false
                    else -> null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun fetchSeasonAirDates(tmdbId: Int, seasonNumber: Int): Map<Int, String> =
        withContext(Dispatchers.IO) {
            if (tmdbId <= 0 || seasonNumber < 0) return@withContext emptyMap()
            val key = "$tmdbId:$seasonNumber"
            seasonDatesCache[key]?.let { return@withContext it }

            val url = "https://api.themoviedb.org/3/tv/$tmdbId/season/$seasonNumber?api_key=$tmdbApiKey&language=tr-TR"
            val result = HashMap<Int, String>()
            try {
                tmdbHttp.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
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

            if (result.isNotEmpty()) {
                seasonDatesCache[key] = result
            }
            result
        }

    private fun searchBestTmdbId(title: String, targetYear: Int?, isSeries: Boolean, lang: String): Int? {
        return try {
            val ep = if (isSeries) "tv" else "movie"
            val enc = URLEncoder.encode(title, "UTF-8")
            val url = "https://api.themoviedb.org/3/search/$ep?api_key=$tmdbApiKey&language=$lang&query=$enc&page=1"

            tmdbHttp.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return null
                if (arr.length() == 0) return null

                val normQuery = normalizeForCompare(title)
                var bestId = 0
                var bestScore = Int.MIN_VALUE

                for (i in 0 until minOf(arr.length(), 8)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optInt("id", 0)
                    if (id <= 0) continue

                    var score = (8 - i) * 5 // preserve TMDB relevance rank baseline
                    val name1 = normalizeForCompare(if (isSeries) o.optString("name") else o.optString("title"))
                    val name2 = normalizeForCompare(if (isSeries) o.optString("original_name") else o.optString("original_title"))
                    if (name1 == normQuery || name2 == normQuery) {
                        score += 60
                    } else if (name1.contains(normQuery) || normQuery.contains(name1)) {
                        score += 25
                    }

                    if (targetYear != null) {
                        val dateStr = if (isSeries) o.optString("first_air_date") else o.optString("release_date")
                        val y = dateStr.take(4).toIntOrNull()
                        if (y != null) {
                            when {
                                y == targetYear -> score += 50
                                abs(y - targetYear) == 1 -> score += 30
                                abs(y - targetYear) > 2 -> score -= 40
                            }
                        }
                    }

                    if (o.optInt("vote_count", 0) >= 20) score += 10

                    if (score > bestScore) {
                        bestScore = score
                        bestId = id
                    }
                }
                bestId.takeIf { it > 0 }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun normalizeForCompare(s: String): String {
        return s.lowercase(Locale.ROOT)
            .replace('ı', 'i').replace('İ', 'i')
            .replace('ş', 's').replace('ğ', 'g')
            .replace('ü', 'u').replace('ö', 'o').replace('ç', 'c')
            .replace(Regex("""[^a-z0-9]"""), "")
    }

    private fun fetchTmdbDetailsFast(tmdbId: Int, isSeries: Boolean, knownImdbId: String?): RichDetailMeta? {
        val ep = if (isSeries) "tv" else "movie"
        val url = "https://api.themoviedb.org/3/$ep/$tmdbId?api_key=$tmdbApiKey&language=tr-TR&append_to_response=external_ids"

        return try {
            tmdbHttp.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val obj = JSONObject(resp.body?.string().orEmpty())

                val vote = obj.optDouble("vote_average", 0.0)
                val tmdbPercent = if (vote > 0.1) (vote * 10.0).roundToInt().coerceIn(1, 100) else null

                val rawDate = if (isSeries) obj.optString("first_air_date") else obj.optString("release_date")
                val releaseDateLabel = formatTurkishDate(rawDate)

                val durationStr = if (isSeries) {
                    val seasons = obj.optInt("number_of_seasons", 0)
                    if (seasons > 0) "$seasons Sezon" else null
                } else {
                    val runtime = obj.optInt("runtime", 0)
                    if (runtime > 0) {
                        val h = runtime / 60
                        val m = runtime % 60
                        when {
                            h > 0 && m > 0 -> "${h}s ${m}dk"
                            h > 0 -> "${h} saat"
                            else -> "$m dk"
                        }
                    } else null
                }

                val imdbId = obj.optJSONObject("external_ids")
                    ?.optString("imdb_id", "")
                    ?.takeIf { it.startsWith("tt") }
                    ?: knownImdbId?.takeIf { it.startsWith("tt") }

                RichDetailMeta(
                    tmdbId = tmdbId,
                    isSeries = isSeries,
                    imdbId = imdbId,
                    imdbScore = imdbId?.let { imdbScoreCache[it] },
                    tmdbPercent = tmdbPercent,
                    releaseDateLabel = releaseDateLabel,
                    durationLabel = durationStr
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun clear() {
        cache.clear()
        imdbScoreCache.clear()
        seasonDatesCache.clear()
    }

    companion object {
        private const val FALLBACK_CS_TMDB_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
        private val TR_MONTHS = arrayOf("Oca", "Şub", "Mar", "Nis", "May", "Haz", "Tem", "Ağu", "Eyl", "Eki", "Kas", "Ara")
    }
}
