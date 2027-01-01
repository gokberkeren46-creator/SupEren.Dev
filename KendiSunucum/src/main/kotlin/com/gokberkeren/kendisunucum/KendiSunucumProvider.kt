package com.gokberkeren.kendisunucum

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class KendiSunucumProvider(
    private val prefs: KendiSunucumPrefs,
    private val scanner: MediaCatalogScanner,
    private val enricher: TmdbPosterEnricher
) : MainAPI() {

    override var mainUrl: String = "https://deporen.local"
    override var name: String = "Depo.Ren"
    override val hasMainPage: Boolean = true
    override var lang: String = "tr"
    override val supportedTypes: Set<TvType> = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "series" to ROW_SERIES,
        "movies" to ROW_MOVIES
    )

    @Volatile
    private var lastMainPageCallAtMs: Long = 0L

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        if (page > 1) return newHomePageResponse(emptyList<HomePageList>(), hasNext = false)

        if (!prefs.isConfigured()) {
            if (request.data == "movies") {
                return newHomePageResponse(emptyList<HomePageList>(), hasNext = false)
            }
            val setupCard = newMovieSearchResponse(
                name = "⚙️ Kurulum Gerekli (Ayarlardan Drive / Sunucu Ekleyin)",
                url = SETUP_ITEM_URL,
                type = TvType.Movie,
                fix = false
            )
            return newHomePageResponse(
                listOf(HomePageList("Depo.Ren — Kurulum", listOf(setupCard))),
                hasNext = false
            )
        }

        val now = System.currentTimeMillis()
        // Only trigger pull-to-refresh on the primary row request so the 2nd row reuses the fresh in-memory cache in 0ms
        val isPullToRefresh = request.data != "movies" && (now - lastMainPageCallAtMs) in 1_500L..45_000L
        if (request.data != "movies") {
            lastMainPageCallAtMs = now
        }

        val catalog = scanner.getCatalog(forceRefresh = isPullToRefresh, allowStale = false)
        if (catalog.isEmpty()) {
            if (request.data == "movies") {
                return newHomePageResponse(emptyList<HomePageList>(), hasNext = false)
            }
            val emptyCard = newMovieSearchResponse(
                name = "⚠️ İçerik Bulunamadı (Ayarları veya Klasörü Kontrol Edin)",
                url = SETUP_ITEM_URL,
                type = TvType.Movie,
                fix = false
            )
            return newHomePageResponse(
                listOf(HomePageList("Depo.Ren", listOf(emptyCard))),
                hasNext = false
            )
        }

        val rows = ArrayList<HomePageList>()
        when (request.data) {
            "series" -> {
                val seriesCards = catalog.filterIsInstance<PersonalCatalogItem.Series>().map { toSearchResponse(it) }
                if (seriesCards.isNotEmpty()) {
                    rows.add(HomePageList(ROW_SERIES, seriesCards))
                }
            }
            "movies" -> {
                val movieCards = catalog.filterIsInstance<PersonalCatalogItem.Movie>().map { toSearchResponse(it) }
                if (movieCards.isNotEmpty()) {
                    rows.add(HomePageList(ROW_MOVIES, movieCards))
                }
            }
            else -> {
                val seriesCards = catalog.filterIsInstance<PersonalCatalogItem.Series>().map { toSearchResponse(it) }
                val movieCards = catalog.filterIsInstance<PersonalCatalogItem.Movie>().map { toSearchResponse(it) }
                if (seriesCards.isNotEmpty()) {
                    rows.add(HomePageList(ROW_SERIES, seriesCards))
                }
                if (movieCards.isNotEmpty()) {
                    rows.add(HomePageList(ROW_MOVIES, movieCards))
                }
            }
        }

        return newHomePageResponse(rows, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty() || !prefs.isConfigured()) return emptyList()
        val catalog = scanner.getCatalog(forceRefresh = false)
        return catalog.filter { item ->
            item.cleanTitle.lowercase(Locale.ROOT).contains(q)
        }.map { toSearchResponse(it) }
    }

    override suspend fun load(url: String): LoadResponse? {
        if (url == SETUP_ITEM_URL || !prefs.isConfigured()) {
            return newMovieLoadResponse(
                name = "Depo.Ren — Kurulum Rehberi",
                url = SETUP_ITEM_URL,
                type = TvType.Movie,
                dataUrl = "{\"setup\":true}"
            ) {
                this.plot = "CloudStream > Ayarlar > Eklentiler > Depo.Ren yanındaki dişli (⚙️) ikonuna tıklayarak:\n\n" +
                    "1) Hızlı Kısa Kod veya Google Drive: Özel kısa kodunuzu, paylaşılan Drive klasör linkinizi (+ isteğe bağlı API Key) veya Google Apps Script Web App adresinizi girin.\n" +
                    "2) WebDAV / HTTP Sunucu: PC, NAS (Synology/QNAP), Nextcloud, Nginx/Caddy veya rclone serve adresinizi (+ varsa kullanıcı adı/şifre) girin.\n" +
                    "3) JSON Katalog: Kendi JSON liste adresinizi girin.\n\n" +
                    "Dosya & Klasör Düzeni: Her içeriği kendi klasörüne koyun (örn. 'Inception (2010)/film.geo' veya 'Breaking Bad/1.bolum.geo'). TMDB poster ve özet doğrudan KLASÖR ADINDAN okunur; .geo (ve .mp4/.mkv) uzantılı videolar ile yanındaki .srt/.vtt altyazılar tıklandığı anda doğrudan oynatılır."
            }
        }

        val itemId = url.substringAfterLast('/')
        val catalog = scanner.getCatalog(forceRefresh = false, enrichBatch = false)
        // Match exact stable ID, or fallback by trailing hash suffix for old v6 bookmarks/Continue Watching!
        val itemHashSuffix = itemId.substringAfterLast('_', "")
        val item = catalog.firstOrNull { it.id == itemId }
            ?: itemHashSuffix.takeIf { it.isNotEmpty() }?.let { suffix ->
                catalog.firstOrNull { it.id.endsWith("_$suffix") }
            }
            ?: return null

        // Ensure TMDB enrichment on detail load for just this 1 item (never blocks on 40 others)
        var resolvedTmdbId: Int? = null
        if (prefs.tmdbEnrichEnabled) {
            val info = enricher.enrich(item.cleanTitle, item.yearHint, item is PersonalCatalogItem.Series)
            if (info != null) {
                resolvedTmdbId = info.tmdbId
                var changed = false
                if (item.posterUrl.isNullOrBlank() && !info.posterUrl.isNullOrBlank()) {
                    item.posterUrl = info.posterUrl; changed = true
                }
                if (item.backdropUrl.isNullOrBlank() && !info.backdropUrl.isNullOrBlank()) {
                    item.backdropUrl = info.backdropUrl; changed = true
                }
                if (item.plot.isNullOrBlank() && !info.overview.isNullOrBlank()) {
                    item.plot = info.overview; changed = true
                }
                if (item.rating == null && info.rating != null) {
                    item.rating = info.rating; changed = true
                }
                if (changed) scanner.persistCurrentCache()
            }
        }

        return when (item) {
            is PersonalCatalogItem.Movie -> {
                val payload = serializeStreamPayload(item.sources)
                newMovieLoadResponse(
                    name = item.cleanTitle,
                    url = url,
                    type = TvType.Movie,
                    dataUrl = payload
                ) {
                    this.posterUrl = item.posterUrl
                    this.backgroundPosterUrl = item.backdropUrl ?: item.posterUrl
                    this.year = item.yearHint
                    this.score = item.rating?.let { Score.from10(it) }
                    this.plot = item.plot ?: "Kaynak dosya: ${item.media.relativePath}"
                }
            }

            is PersonalCatalogItem.Series -> {
                val seasonMetaMap: Map<Int, Map<Int, TmdbEpisodeMeta>> = if (prefs.tmdbEnrichEnabled && resolvedTmdbId != null) {
                    val distinctSeasons = item.episodes.map { it.season }.distinct()
                    coroutineScope {
                        distinctSeasons.map { sNum ->
                            async { sNum to enricher.fetchSeasonEpisodes(resolvedTmdbId, sNum) }
                        }.awaitAll().toMap()
                    }
                } else {
                    emptyMap()
                }

                val csEpisodes = ArrayList<Episode>(item.episodes.size)
                for (ep in item.episodes) {
                    val payload = serializeStreamPayload(ep.sources)
                    val epMeta = seasonMetaMap[ep.season]?.get(ep.episode)
                    csEpisodes.add(
                        newEpisode(
                            url = payload,
                            fix = false,
                            initializer = {
                                this.name = epMeta?.name?.takeIf { it.isNotBlank() } ?: ep.title.takeIf { it.isNotBlank() }
                                this.season = ep.season
                                this.episode = ep.episode
                                this.description = epMeta?.overview?.takeIf { it.isNotBlank() }
                                this.posterUrl = epMeta?.stillUrl ?: item.backdropUrl ?: item.posterUrl
                                this.runTime = epMeta?.runtimeMinutes
                                epMeta?.airDate?.let { addDate(it) }
                            }
                        )
                    )
                }
                newTvSeriesLoadResponse(
                    name = item.cleanTitle,
                    url = url,
                    type = TvType.TvSeries,
                    episodes = csEpisodes
                ) {
                    this.posterUrl = item.posterUrl
                    this.backgroundPosterUrl = item.backdropUrl ?: item.posterUrl
                    this.year = item.yearHint
                    this.score = item.rating?.let { Score.from10(it) }
                    this.plot = item.plot ?: "${item.episodes.size} bölüm bulundu."
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isBlank() || !data.trim().startsWith("{")) return false
        val rootObj = try { JSONObject(data) } catch (_: Throwable) { return false }

        // Support BOTH new multi-source `{"sources":[...]}` and legacy single-source `{"url":"..."}` payloads
        val sourceObjects = ArrayList<JSONObject>()
        val sourcesArr = rootObj.optJSONArray("sources")
        if (sourcesArr != null && sourcesArr.length() > 0) {
            for (i in 0 until sourcesArr.length()) {
                sourcesArr.optJSONObject(i)?.let { sourceObjects.add(it) }
            }
        } else if (rootObj.optString("url", "").startsWith("http")) {
            sourceObjects.add(rootObj)
        }
        if (sourceObjects.isEmpty()) return false

        // Fetch fresh OAuth Bearer token ONCE for all Drive v3 API streams & subtitles
        val needsDriveToken = sourceObjects.any {
            it.optString("url", "").contains("googleapis.com/drive/v3/files/", ignoreCase = true)
        }
        val freshToken = if (needsDriveToken) scanner.getFreshBridgeToken() else null

        val seenSubUrls = HashSet<String>()
        var emittedAny = false

        for (obj in sourceObjects) {
            val streamUrl = obj.optString("url", "").trim()
            if (!streamUrl.startsWith("http")) continue

            val rawName = obj.optString("name", "Depo.Ren")
            val quality = obj.optInt("quality", 1080)
            val headersMap = parseHeadersJson(obj.optJSONObject("headers")).toMutableMap()

            if (!freshToken.isNullOrBlank() && streamUrl.contains("googleapis.com/drive/v3/files/", ignoreCase = true)) {
                headersMap["Authorization"] = "Bearer $freshToken"
            }

            val subsArr = obj.optJSONArray("subtitles")
            if (subsArr != null) {
                for (i in 0 until subsArr.length()) {
                    val so = subsArr.optJSONObject(i) ?: continue
                    val sUrl = so.optString("url", "").trim()
                    if (!sUrl.startsWith("http") || !seenSubUrls.add(sUrl)) continue
                    val sLang = so.optString("lang", "Türkçe")
                    val sHeaders = parseHeadersJson(so.optJSONObject("headers")).toMutableMap()
                    if (!freshToken.isNullOrBlank() && sUrl.contains("googleapis.com/drive/v3/files/", ignoreCase = true)) {
                        sHeaders["Authorization"] = "Bearer $freshToken"
                    }
                    subtitleCallback(
                        newSubtitleFile(lang = sLang, url = sUrl) {
                            if (sHeaders.isNotEmpty()) {
                                this.headers = sHeaders
                            }
                        }
                    )
                }
            }

            val isHls = streamUrl.lowercase(Locale.ROOT).contains(".m3u8")
            val linkType = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            val displayStem = rawName.substringBeforeLast('.').ifBlank { rawName }.take(32)
            val qBadge = when {
                quality >= 2160 && !displayStem.contains("2160") && !displayStem.contains("4k", true) -> " (4K)"
                else -> ""
            }

            callback(
                newExtractorLink(
                    source = this.name,
                    name = "${prefs.serverDisplayName} • $displayStem$qBadge",
                    url = streamUrl,
                    type = linkType
                ) {
                    this.quality = quality
                    if (headersMap.isNotEmpty()) {
                        this.headers = headersMap
                    }
                }
            )
            emittedAny = true
        }

        return emittedAny
    }

    private fun toSearchResponse(item: PersonalCatalogItem): SearchResponse {
        val itemUrl = "$mainUrl/item/${item.id}"
        return when (item) {
            is PersonalCatalogItem.Movie -> newMovieSearchResponse(
                name = item.cleanTitle,
                url = itemUrl,
                type = TvType.Movie,
                fix = false
            ) {
                this.posterUrl = item.posterUrl
                this.year = item.yearHint
                this.score = item.rating?.let { Score.from10(it) }
            }

            is PersonalCatalogItem.Series -> newTvSeriesSearchResponse(
                name = item.cleanTitle,
                url = itemUrl,
                type = TvType.TvSeries,
                fix = false
            ) {
                this.posterUrl = item.posterUrl
                this.year = item.yearHint
                this.score = item.rating?.let { Score.from10(it) }
            }
        }
    }

    private fun serializeStreamPayload(sources: List<MediaStreamFile>): String {
        val root = JSONObject()
        val arr = JSONArray()
        for (media in sources) {
            val o = JSONObject()
            o.put("url", media.streamUrl)
            o.put("name", media.rawName)
            o.put("quality", media.qualityHint)

            val hObj = JSONObject()
            media.headers.forEach { (k, v) -> hObj.put(k, v) }
            o.put("headers", hObj)

            val subsArr = JSONArray()
            for (sub in media.subtitles) {
                val so = JSONObject()
                so.put("lang", sub.langLabel)
                so.put("url", sub.url)
                val sh = JSONObject()
                sub.headers.forEach { (k, v) -> sh.put(k, v) }
                so.put("headers", sh)
                subsArr.put(so)
            }
            o.put("subtitles", subsArr)
            arr.put(o)
        }
        root.put("sources", arr)
        return root.toString()
    }

    private fun parseHeadersJson(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val map = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k, "")
            if (k.isNotBlank() && v.isNotBlank()) {
                map[k] = v
            }
        }
        return map
    }

    companion object {
        private const val SETUP_ITEM_URL = "https://deporen.local/setup"
        private const val ROW_SERIES = "📺 Dizilerim"
        private const val ROW_MOVIES = "🎬 Filmlerim"
    }
}
