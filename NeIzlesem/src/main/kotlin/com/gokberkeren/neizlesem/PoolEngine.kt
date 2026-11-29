package com.gokberkeren.neizlesem

import android.app.Activity
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.AppContextUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class MediaFormat(val label: String) {
    ANY("Farketmez"),
    MOVIE("🎬 Film"),
    SERIES("📺 Dizi")
}

enum class SourceScope(val label: String) {
    ALL_SITES("Tüm Siteler"),
    CURRENT_SITE("Sadece Açık Site")
}

enum class YearPeriod(val label: String, val minYear: Int?, val maxYear: Int?) {
    ANY("Farketmez", null, null),
    Y2000_PLUS("2000+", 2000, null),
    Y2015_PLUS("2015+", 2015, null),
    Y2020_PLUS("2020+", 2020, null),
    Y2025_PLUS("2025+", 2025, null);

    fun matches(year: Int?): Boolean {
        if (this == ANY) return true
        val y = year ?: return false
        if (minYear != null && y < minYear) return false
        if (maxYear != null && y > maxYear) return false
        return true
    }
}

data class FilterState(
    val format: MediaFormat = MediaFormat.ANY,
    val category: String = CATEGORY_ANY,
    val yearPeriod: YearPeriod = YearPeriod.ANY,
    val minImdb: Double = 0.0,
    val minTmdbPercent: Int = 0,
    val scope: SourceScope = SourceScope.ALL_SITES
) {
    companion object {
        const val CATEGORY_ANY = "Farketmez"
        val CATEGORIES = listOf(
            CATEGORY_ANY,
            "Aksiyon",
            "Komedi",
            "Korku",
            "Bilim Kurgu",
            "Gerilim",
            "Dram",
            "Macera",
            "Animasyon",
            "Suç",
            "Romantik",
            "Aile"
        )
        val IMDB_OPTIONS = listOf(
            "Farketmez" to 0.0,
            "6.0+" to 6.0,
            "7.0+" to 7.0,
            "7.5+" to 7.5,
            "8.0+" to 8.0
        )
        val TMDB_PERCENT_OPTIONS = listOf(
            "Farketmez" to 0,
            "%60+" to 60,
            "%70+" to 70,
            "%75+" to 75,
            "%80+" to 80
        )
    }
}

data class PickCandidate(
    val response: SearchResponse,
    val apiName: String,
    val sectionTitle: String,
    val score: Double?,           // Real IMDb rating (0.0..10.0)
    val tmdbPercent: Int? = null, // TMDB User Approval % (0..100)
    val year: Int? = null,
    val tags: List<String>,
    val posterOverrideUrl: String? = null,
    val displayTitle: String? = null,
    val overview: String? = null
)

class PoolEngine {

    private data class CachedMeta(val score: Double?, val year: Int?, val tags: List<String>)

    private val tmdbClient = TmdbClient()
    private var cachedPool: List<PickCandidate> = emptyList()
    private var cachedPoolAtMs: Long = 0L
    private var cachedScopeKey: String = ""
    private val metaCache = ConcurrentHashMap<String, CachedMeta>()
    private val recentShownUrls = LinkedHashSet<String>()
    private val recentTmdbIds = LinkedHashSet<Int>()

    fun clear() {
        cachedPool = emptyList()
        cachedPoolAtMs = 0L
        cachedScopeKey = ""
        metaCache.clear()
        recentShownUrls.clear()
        recentTmdbIds.clear()
        tmdbClient.clear()
    }

    suspend fun drawThree(filter: FilterState, currentApiName: String?): List<PickCandidate> =
        withContext(Dispatchers.IO) {
            val results = ArrayList<PickCandidate>(3)
            val seenTitles = HashSet<String>()

            // Phase 1: Hybrid Verified TMDB Discovery (enforcing BOTH minTmdbPercent AND minImdb!)
            val tmdbMatches = tryDrawFromTmdb(filter, currentApiName)
            for (m in tmdbMatches) {
                val norm = normalizeTitle(m.displayTitle ?: m.response.name)
                if (norm.isNotEmpty() && seenTitles.add(norm)) {
                    results.add(m)
                    if (results.size == 3) break
                }
            }

            // Phase 2: Fallback / top-up from installed providers' mainPage pool if < 3 matched
            if (results.size < 3) {
                val fallbackPicks = drawFromProviderPool(filter, currentApiName, 3 - results.size, seenTitles)
                results.addAll(fallbackPicks)
            }

            if (results.isNotEmpty()) {
                if (recentShownUrls.size > 60) recentShownUrls.clear()
                results.forEach { recentShownUrls.add(it.response.url) }
            }
            results
        }

    private suspend fun tryDrawFromTmdb(filter: FilterState, currentApiName: String?): List<PickCandidate> {
        val apis = selectSearchApis(filter.scope, currentApiName)
        if (apis.isEmpty()) return emptyList()

        val rawTmdb = tmdbClient.discoverCandidates(
            format = filter.format,
            category = filter.category,
            minImdb = filter.minImdb,
            minTmdbPercent = filter.minTmdbPercent,
            yearPeriod = filter.yearPeriod
        )
        if (rawTmdb.isEmpty()) return emptyList()

        val filteredByPct = if (filter.minTmdbPercent > 0) {
            rawTmdb.filter { (it.tmdbPercent ?: 0) >= filter.minTmdbPercent }
        } else {
            rawTmdb
        }
        if (filteredByPct.isEmpty()) return emptyList()

        val freshTmdb = filteredByPct.filter { it.id !in recentTmdbIds }
            .ifEmpty { filteredByPct }
            .take(10)

        val verified = coroutineScope {
            freshTmdb.map { item ->
                async {
                    verifyTmdbOnProviders(item, apis, filter)
                }
            }.awaitAll().filterNotNull()
        }

        if (recentTmdbIds.size > 80) recentTmdbIds.clear()
        val picked = verified.take(3)
        freshTmdb.take(6).forEach { recentTmdbIds.add(it.id) }
        return picked
    }

    private suspend fun verifyTmdbOnProviders(
        item: TmdbSuggestion,
        apis: List<MainAPI>,
        filter: FilterState
    ): PickCandidate? {
        val queries = listOf(item.title, item.originalTitle)
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinctBy { it.lowercase(Locale.ROOT) }

        val targetNorms = queries.map { normalizeTitle(it) }.filter { it.isNotEmpty() }
        if (targetNorms.isEmpty()) return null

        val candidateProviders = apis.shuffled().take(5)
        val matches = coroutineScope {
            candidateProviders.map { api ->
                async {
                    withTimeoutOrNull(4_200L) {
                        findMatchInProvider(api, queries, item, targetNorms)
                    }
                }
            }.awaitAll().filterNotNull()
        }

        val best = matches.firstOrNull { it.url !in recentShownUrls } ?: matches.firstOrNull() ?: return null

        // Resolve real IMDb rating (Cinemeta -> provider search score -> provider load score)
        var imdbRating = tmdbClient.fetchRealImdbRating(item.id, item.isMovie)
            ?: extractSearchScore(best)

        if (imdbRating == null && filter.minImdb > 0.0) {
            val api = APIHolder.getApiFromNameNull(best.apiName)
            val loaded = withTimeoutOrNull(3_200L) {
                try { api?.load(best.url) } catch (_: Throwable) { null }
            }
            imdbRating = extractLoadScore(loaded)
        }

        // Enforce strict minimum IMDb filter if selected!
        if (filter.minImdb > 0.0 && (imdbRating == null || imdbRating < filter.minImdb)) {
            return null
        }

        val display = if (item.year != null && !item.title.contains(item.year)) {
            "${item.title} (${item.year})"
        } else {
            item.title
        }

        return PickCandidate(
            response = best,
            apiName = best.apiName,
            sectionTitle = filter.category,
            score = imdbRating,
            tmdbPercent = item.tmdbPercent,
            year = item.year?.toIntOrNull(),
            tags = listOf(filter.category),
            posterOverrideUrl = item.posterUrl,
            displayTitle = display,
            overview = item.overview
        )
    }

    private suspend fun findMatchInProvider(
        api: MainAPI,
        queries: List<String>,
        item: TmdbSuggestion,
        targetNorms: List<String>
    ): SearchResponse? {
        val targetYear = item.year?.toIntOrNull()
        for (q in queries) {
            try {
                val searchResults = api.search(q).orEmpty()
                val hit = searchResults.firstOrNull { sr ->
                    val expectedFormat = if (item.isMovie) MediaFormat.MOVIE else MediaFormat.SERIES
                    if (!matchesFormat(sr.type, expectedFormat)) return@firstOrNull false
                    // Prevent matching an old/new remake if the provider title explicitly carries a year
                    val srYear = extractYearFromTitle(sr.name)
                    if (targetYear != null && srYear != null && kotlin.math.abs(srYear - targetYear) > 1) {
                        return@firstOrNull false
                    }
                    val srNorm = normalizeTitle(sr.name)
                    if (srNorm.isEmpty()) return@firstOrNull false
                    targetNorms.any { t ->
                        srNorm == t ||
                            (t.length >= 4 && srNorm.contains(t)) ||
                            (srNorm.length >= 4 && t.contains(srNorm))
                    }
                }
                if (hit != null) return hit
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private suspend fun drawFromProviderPool(
        filter: FilterState,
        currentApiName: String?,
        needed: Int,
        seenTitles: MutableSet<String>
    ): List<PickCandidate> {
        val pool = loadPool(filter.scope, currentApiName)
        if (pool.isEmpty()) return emptyList()

        val allowAnime = filter.category == "Animasyon"
        val byFormat = pool.filter {
            matchesFormat(it.response.type, filter.format) &&
                !isExcludedAsianContent(it, allowAnime)
        }
        if (byFormat.isEmpty()) return emptyList()

        val byCategory = if (filter.category == FilterState.CATEGORY_ANY) {
            byFormat
        } else {
            val direct = byFormat.filter { matchesCategory(it, filter.category) }
            if (direct.size >= needed) direct else byFormat
        }

        val fresh = byCategory.filter { it.response.url !in recentShownUrls }.shuffled()
        val fallback = byCategory.filter { it.response.url in recentShownUrls }.shuffled()
        val ordered = fresh + fallback

        val needsImdb = filter.minImdb > 0.0
        val needsTmdbPct = filter.minTmdbPercent > 0
        val needsYear = filter.yearPeriod != YearPeriod.ANY
        val needsCatVerify = filter.category != FilterState.CATEGORY_ANY
        val out = ArrayList<PickCandidate>(needed)

        if (!needsImdb && !needsTmdbPct && !needsYear && !needsCatVerify) {
            for (c in ordered) {
                val norm = normalizeTitle(c.response.name)
                if (norm.isNotEmpty() && seenTitles.add(norm)) {
                    val isMov = matchesFormat(c.response.type, MediaFormat.MOVIE)
                    val pct = tmdbClient.lookupTmdbPercentByTitle(c.response.name, isMov)
                    out.add(c.copy(tmdbPercent = pct))
                    if (out.size == needed) break
                }
            }
        } else {
            val batch = ordered.take(20)
            val enriched = coroutineScope {
                batch.map { cand -> async { enrichCandidate(cand) } }.awaitAll()
            }
            for (c in enriched) {
                val norm = normalizeTitle(c.response.name)
                if (norm.isEmpty() || norm in seenTitles) continue
                val scoreOk = !needsImdb || (c.score != null && c.score >= filter.minImdb)
                val pctOk = !needsTmdbPct || (c.tmdbPercent != null && c.tmdbPercent >= filter.minTmdbPercent)
                val yearOk = !needsYear || filter.yearPeriod.matches(c.year)
                val catOk = !needsCatVerify || matchesCategory(c, filter.category)
                if (scoreOk && pctOk && yearOk && catOk) {
                    seenTitles.add(norm)
                    out.add(c)
                    if (out.size == needed) break
                }
            }
        }
        return out
    }

    fun openCandidate(activity: Activity, candidate: PickCandidate) {
        try {
            with(AppContextUtils) {
                activity.loadSearchResult(candidate.response, 0, null)
            }
            return
        } catch (_: Throwable) {
        }
        try {
            AppContextUtils.loadSearchResult(candidate.response, 0, null)
            return
        } catch (_: Throwable) {
        }
    }

    private fun selectSearchApis(scope: SourceScope, currentApiName: String?): List<MainAPI> {
        val allApis = try {
            APIHolder.apis.filter { isEligibleProvider(it) }
        } catch (_: Throwable) {
            emptyList()
        }
        if (allApis.isEmpty()) return emptyList()
        return when (scope) {
            SourceScope.CURRENT_SITE -> {
                val match = if (!currentApiName.isNullOrBlank()) {
                    allApis.filter { it.name.equals(currentApiName, ignoreCase = true) }
                } else emptyList()
                match.ifEmpty { allApis.shuffled().take(5) }
            }
            SourceScope.ALL_SITES -> {
                val trApis = allApis.filter { it.lang.equals("tr", ignoreCase = true) }
                (if (trApis.isNotEmpty()) trApis else allApis).shuffled().take(6)
            }
        }
    }

    private suspend fun loadPool(scope: SourceScope, currentApiName: String?): List<PickCandidate> {
        val now = System.currentTimeMillis()
        val scopeKey = "${scope.name}:${currentApiName.orEmpty()}"
        if (cachedPool.isNotEmpty() && cachedScopeKey == scopeKey && (now - cachedPoolAtMs) < CACHE_TTL_MS) {
            return cachedPool
        }

        val allApis = try {
            APIHolder.apis.filter { isEligibleProvider(it) }
        } catch (_: Throwable) {
            emptyList()
        }
        if (allApis.isEmpty()) return emptyList()

        val selectedApis = when (scope) {
            SourceScope.CURRENT_SITE -> {
                val match = if (!currentApiName.isNullOrBlank()) {
                    allApis.filter { it.name.equals(currentApiName, ignoreCase = true) }
                } else emptyList()
                match.ifEmpty { allApis.shuffled().take(6) }
            }
            SourceScope.ALL_SITES -> {
                val trApis = allApis.filter { it.lang.equals("tr", ignoreCase = true) }
                val base = if (trApis.size >= 2) trApis else allApis
                base.shuffled().take(8)
            }
        }

        val gathered = coroutineScope {
            selectedApis.map { api ->
                async { fetchFromApi(api) }
            }.awaitAll().flatten()
        }

        val deduped = LinkedHashMap<String, PickCandidate>()
        for (item in gathered) {
            if (item.response.url.isNotBlank() && item.response.name.isNotBlank()) {
                deduped.putIfAbsent(item.response.url, item)
            }
        }
        val finalPool = deduped.values.toList()
        if (finalPool.isNotEmpty()) {
            cachedPool = finalPool
            cachedPoolAtMs = now
            cachedScopeKey = scopeKey
        }
        return finalPool
    }

    private suspend fun fetchFromApi(api: MainAPI): List<PickCandidate> {
        val out = ArrayList<PickCandidate>()
        val pages = api.mainPage.take(4)
        if (pages.isEmpty()) return out

        for (req in pages) {
            val resp = withTimeoutOrNull(4_500L) {
                try {
                    api.getMainPage(1, MainPageRequest(req.name, req.data, req.horizontalImages))
                } catch (_: Throwable) {
                    null
                }
            } ?: continue

            for (list in resp.items) {
                val secName = list.name
                for (sr in list.list) {
                    if (isLiveOrInvalidType(sr.type)) continue
                    val score = extractSearchScore(sr)
                    out.add(
                        PickCandidate(
                            response = sr,
                            apiName = api.name,
                            sectionTitle = secName,
                            score = score,
                            tags = listOf(secName)
                        )
                    )
                }
            }
        }
        return out
    }

    private suspend fun enrichCandidate(cand: PickCandidate): PickCandidate {
        val isMov = matchesFormat(cand.response.type, MediaFormat.MOVIE)
        val pct = cand.tmdbPercent ?: tmdbClient.lookupTmdbPercentByTitle(cand.response.name, isMov)
        val titleYear = cand.year ?: extractYearFromTitle(cand.response.name)
        val cached = metaCache[cand.response.url]
        if (cached != null) {
            return cand.copy(
                score = cached.score ?: cand.score,
                tmdbPercent = pct,
                year = cached.year ?: titleYear,
                tags = (cand.tags + cached.tags).distinct()
            )
        }
        val api = APIHolder.getApiFromNameNull(cand.apiName) ?: return cand.copy(tmdbPercent = pct, year = titleYear)
        val loaded: LoadResponse? = withTimeoutOrNull(4_000L) {
            try {
                api.load(cand.response.url)
            } catch (_: Throwable) {
                null
            }
        }
        if (loaded == null) return cand.copy(tmdbPercent = pct, year = titleYear)

        val loadedScore = extractLoadScore(loaded) ?: cand.score
        val loadedYear = loaded.year ?: titleYear
        val loadedTags = loaded.tags.orEmpty()
        metaCache[cand.response.url] = CachedMeta(loadedScore, loadedYear, loadedTags)
        return cand.copy(
            score = loadedScore,
            tmdbPercent = pct,
            year = loadedYear,
            tags = (cand.tags + loadedTags).distinct()
        )
    }

    private fun extractYearFromTitle(raw: String): Int? {
        val m = Regex("""\b(19\d{2}|20\d{2})\b""").find(raw) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    private fun normalizeTitle(raw: String): String {
        var s = raw.lowercase(Locale.ROOT)
        s = s.replace(Regex("""\b(türkçe\s*dublaj|altyazılı|izle|1080p|720p|full\s*hd)\b"""), " ")
        s = s.replace(Regex("""\(\s*(19|20)\d{2}\s*\)"""), " ")
        s = s.replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()
        return s
    }

    private fun isEligibleProvider(api: MainAPI): Boolean {
        if (!api.hasMainPage) return false
        val types = api.supportedTypes
        if (types.contains(TvType.NSFW)) return false
        if (types.size == 1 && types.contains(TvType.Live)) return false
        return true
    }

    private fun isLiveOrInvalidType(type: TvType?): Boolean {
        return type == TvType.Live || type == TvType.NSFW || type == TvType.AsianDrama
    }

    private fun isExcludedAsianContent(cand: PickCandidate, allowAnime: Boolean): Boolean {
        val t = cand.response.type
        if (t == TvType.AsianDrama) return true
        if (!allowAnime && (t == TvType.Anime || t == TvType.AnimeMovie)) return true
        val combined = "${cand.response.name} ${cand.sectionTitle} ${cand.tags.joinToString(" ")}".lowercase(Locale.ROOT)
        if (combined.contains("kore ") || combined.contains("k-drama") || combined.contains("kdrama") ||
            combined.contains("asya dizi") || combined.contains("hint film") || combined.contains("bollywood")
        ) {
            return true
        }
        // Reject Hangul / CJK / Thai / Devanagari scripts in title
        return cand.response.name.any { ch ->
            val block = Character.UnicodeBlock.of(ch)
            block == Character.UnicodeBlock.HANGUL_SYLLABLES ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                block == Character.UnicodeBlock.THAI ||
                block == Character.UnicodeBlock.DEVANAGARI
        }
    }

    private fun matchesFormat(type: TvType?, format: MediaFormat): Boolean {
        return when (format) {
            MediaFormat.ANY -> !isLiveOrInvalidType(type)
            MediaFormat.MOVIE -> type == TvType.Movie || type == TvType.AnimeMovie || type == TvType.Documentary
            MediaFormat.SERIES -> type == TvType.TvSeries || type == TvType.Anime || type == TvType.AsianDrama || type == TvType.Cartoon
        }
    }

    private fun matchesCategory(cand: PickCandidate, category: String): Boolean {
        if (category == FilterState.CATEGORY_ANY) return true
        val keywords = CATEGORY_KEYWORDS[category] ?: listOf(category.lowercase(Locale.ROOT))
        val haystack = (cand.tags + cand.sectionTitle).joinToString(" ").lowercase(Locale.ROOT)
        return keywords.any { kw -> haystack.contains(kw) }
    }

    private fun extractSearchScore(sr: SearchResponse): Double? {
        return try {
            val mScore = sr.javaClass.methods.firstOrNull { it.name == "getScore" && it.parameterTypes.isEmpty() }
            val scoreObj = mScore?.invoke(sr) ?: return null
            val m = scoreObj.javaClass.getMethod("toDouble", Int::class.javaPrimitiveType)
            val v = (m.invoke(scoreObj, 10) as? Double) ?: return null
            if (v in 0.1..10.0) v else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractLoadScore(resp: LoadResponse?): Double? {
        if (resp == null) return null
        return try {
            val scoreObj = resp.score
            if (scoreObj != null) {
                val m = scoreObj.javaClass.getMethod("toDouble", Int::class.javaPrimitiveType)
                val v = (m.invoke(scoreObj, 10) as? Double)
                if (v != null && v in 0.1..10.0) return v
            }
            val ratingMethod = resp.javaClass.methods.firstOrNull {
                it.name == "getRating" && it.parameterTypes.isEmpty()
            }
            val r = ratingMethod?.invoke(resp) as? Int
            if (r != null && r > 0) (r / 1000.0).coerceIn(0.1, 10.0) else null
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val CACHE_TTL_MS = 10L * 60_000L

        private val CATEGORY_KEYWORDS = mapOf(
            "Aksiyon" to listOf("aksiyon", "action", "savaş", "war"),
            "Komedi" to listOf("komedi", "comedy"),
            "Korku" to listOf("korku", "horror"),
            "Bilim Kurgu" to listOf("bilim kurgu", "bilim-kurgu", "sci-fi", "science fiction"),
            "Gerilim" to listOf("gerilim", "thriller", "gizem", "mystery"),
            "Dram" to listOf("dram", "drama"),
            "Macera" to listOf("macera", "adventure", "fantastik", "fantasy"),
            "Animasyon" to listOf("animasyon", "animation", "anime", "çizgi"),
            "Suç" to listOf("suç", "crime", "polisiye"),
            "Romantik" to listOf("romantik", "romance", "aşk"),
            "Aile" to listOf("aile", "family", "çocuk")
        )
    }
}
