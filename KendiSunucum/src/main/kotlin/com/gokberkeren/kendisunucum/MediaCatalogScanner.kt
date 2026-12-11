package com.gokberkeren.kendisunucum

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class SubtitleTrack(
    val langLabel: String,
    val url: String,
    val headers: Map<String, String> = emptyMap()
)

data class MediaStreamFile(
    val rawName: String,
    val relativePath: String,
    val streamUrl: String,
    val headers: Map<String, String> = emptyMap(),
    val qualityHint: Int = 1080,
    val subtitles: List<SubtitleTrack> = emptyList()
)

data class SeriesEpisodeEntry(
    val season: Int,
    val episode: Int,
    val title: String,
    val media: MediaStreamFile
)

sealed class PersonalCatalogItem {
    abstract val id: String
    abstract val cleanTitle: String
    abstract val yearHint: Int?
    abstract var posterUrl: String?
    abstract var backdropUrl: String?
    abstract var plot: String?

    data class Movie(
        override val id: String,
        override val cleanTitle: String,
        override val yearHint: Int?,
        val media: MediaStreamFile,
        override var posterUrl: String? = null,
        override var backdropUrl: String? = null,
        override var plot: String? = null
    ) : PersonalCatalogItem()

    data class Series(
        override val id: String,
        override val cleanTitle: String,
        override val yearHint: Int?,
        val episodes: List<SeriesEpisodeEntry>,
        override var posterUrl: String? = null,
        override var backdropUrl: String? = null,
        override var plot: String? = null
    ) : PersonalCatalogItem()
}

private data class RawDiscoveredFile(
    val name: String,
    val path: String, // e.g. "Diziler/Breaking Bad/Season 1/S01E01.mkv"
    val url: String,
    val headers: Map<String, String>
)

class MediaCatalogScanner(
    private val prefs: KendiSunucumPrefs,
    private val enricher: TmdbPosterEnricher
) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val mutex = Mutex()
    private var cachedItems: List<PersonalCatalogItem> = emptyList()
    private var cachedAtMs: Long = 0L
    private var cachedConfigSig: String = ""

    fun invalidateCache() {
        cachedItems = emptyList()
        cachedAtMs = 0L
        cachedConfigSig = ""
    }

    suspend fun getCatalog(forceRefresh: Boolean = false): List<PersonalCatalogItem> = withContext(Dispatchers.IO) {
        if (!prefs.isConfigured()) return@withContext emptyList()

        val sig = "${prefs.effectiveMode()}|${prefs.serverUrl}|${prefs.driveApiKey}|${prefs.username}|${prefs.tmdbEnrichEnabled}"
        val now = System.currentTimeMillis()
        mutex.withLock {
            if (!forceRefresh && sig == cachedConfigSig && cachedItems.isNotEmpty() && (now - cachedAtMs) < CACHE_TTL_MS) {
                return@withContext cachedItems
            }
        }

        val items = when (prefs.effectiveMode()) {
            ServerMode.DRIVE -> scanGoogleDrive()
            ServerMode.JSON -> scanJsonOrAppsScript()
            ServerMode.WEBDAV_HTTP, ServerMode.AUTO -> scanWebDavOrHttpIndex()
        }

        if (prefs.tmdbEnrichEnabled && items.isNotEmpty()) {
            coroutineScope {
                // Enrich up to first 40 items in parallel batches for snappy home screen posters
                items.take(40).map { item ->
                    async {
                        if (item.posterUrl.isNullOrBlank()) {
                            val info = enricher.enrich(
                                cleanTitle = item.cleanTitle,
                                yearHint = item.yearHint,
                                isSeries = item is PersonalCatalogItem.Series
                            )
                            if (info != null) {
                                if (item.posterUrl.isNullOrBlank()) item.posterUrl = info.posterUrl
                                if (item.backdropUrl.isNullOrBlank()) item.backdropUrl = info.backdropUrl
                                if (item.plot.isNullOrBlank()) item.plot = info.overview
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        mutex.withLock {
            cachedItems = items
            cachedAtMs = System.currentTimeMillis()
            cachedConfigSig = sig
        }
        items
    }

    // =========================================================================
    // 1) GOOGLE DRIVE (API v3 with key OR zero-key public embeddedfolderview)
    // =========================================================================
    private fun scanGoogleDrive(): List<PersonalCatalogItem> {
        val folderId = extractDriveFolderId(prefs.serverUrl) ?: return emptyList()
        val apiKey = prefs.driveApiKey

        val rawFiles = if (apiKey.isNotBlank()) {
            val collected = ArrayList<RawDiscoveredFile>()
            scanDriveApiFolderRecursive(folderId, apiKey, parentPath = "", depth = 0, out = collected)
            collected
        } else {
            scanPublicDriveEmbeddedFolder(folderId)
        }
        return groupRawFilesIntoCatalog(rawFiles)
    }

    private fun extractDriveFolderId(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        Regex("""/folders/([a-zA-Z0-9_-]{15,})""").find(trimmed)?.groupValues?.get(1)?.let { return it }
        Regex("""[?&]id=([a-zA-Z0-9_-]{15,})""").find(trimmed)?.groupValues?.get(1)?.let { return it }
        if (!trimmed.startsWith("http") && trimmed.all { it.isLetterOrDigit() || it == '-' || it == '_' } && trimmed.length >= 15) {
            return trimmed
        }
        return null
    }

    private fun scanDriveApiFolderRecursive(
        folderId: String,
        apiKey: String,
        parentPath: String,
        depth: Int,
        out: MutableList<RawDiscoveredFile>
    ) {
        if (depth > 2 || out.size > 800) return
        val q = URLEncoder.encode("'$folderId' in parents and trashed = false", "UTF-8")
        val url = "https://www.googleapis.com/drive/v3/files?q=$q&fields=files(id,name,mimeType)&pageSize=1000&supportsAllDrives=true&includeItemsFromAllDrives=true&key=$apiKey"
        val body = httpGet(url, emptyMap()) ?: return
        val files = try { JSONObject(body).optJSONArray("files") } catch (_: Throwable) { null } ?: return

        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            val id = f.optString("id", "")
            val name = f.optString("name", "")
            val mime = f.optString("mimeType", "")
            if (id.isBlank() || name.isBlank()) continue

            val relPath = if (parentPath.isEmpty()) name else "$parentPath/$name"
            if (mime == "application/vnd.google-apps.folder") {
                scanDriveApiFolderRecursive(id, apiKey, relPath, depth + 1, out)
            } else if (isVideoFile(name) || isSubtitleFile(name)) {
                val streamUrl = "https://www.googleapis.com/drive/v3/files/$id?alt=media&acknowledgeAbuse=true&key=$apiKey"
                out.add(RawDiscoveredFile(name = name, path = relPath, url = streamUrl, headers = emptyMap()))
            }
        }
    }

    private fun scanPublicDriveEmbeddedFolder(folderId: String): List<RawDiscoveredFile> {
        val url = "https://drive.google.com/embeddedfolderview?id=$folderId#list"
        val html = httpGet(url, emptyMap()) ?: return emptyList()
        val doc = Jsoup.parse(html)
        val out = ArrayList<RawDiscoveredFile>()

        val entries = doc.select("div.flip-entry")
        for (entry in entries) {
            val linkHref = entry.selectFirst("a[href]")?.attr("href").orEmpty()
            val title = entry.selectFirst("div.flip-entry-title")?.text()?.trim().orEmpty()
            if (title.isBlank()) continue

            // Subfolder link?
            val subFolderId = Regex("""/folders/([a-zA-Z0-9_-]{15,})""").find(linkHref)?.groupValues?.get(1)
            if (subFolderId != null && subFolderId != folderId) {
                val subUrl = "https://drive.google.com/embeddedfolderview?id=$subFolderId#list"
                val subHtml = httpGet(subUrl, emptyMap())
                if (subHtml != null) {
                    val subDoc = Jsoup.parse(subHtml)
                    for (subEntry in subDoc.select("div.flip-entry")) {
                        val subHref = subEntry.selectFirst("a[href]")?.attr("href").orEmpty()
                        val subTitle = subEntry.selectFirst("div.flip-entry-title")?.text()?.trim().orEmpty()
                        val fileId = Regex("""/file/d/([a-zA-Z0-9_-]{15,})""").find(subHref)?.groupValues?.get(1)
                        if (fileId != null && (isVideoFile(subTitle) || isSubtitleFile(subTitle))) {
                            val dl = "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
                            out.add(RawDiscoveredFile(subTitle, "$title/$subTitle", dl, emptyMap()))
                        }
                    }
                }
                continue
            }

            val fileId = Regex("""/file/d/([a-zA-Z0-9_-]{15,})""").find(linkHref)?.groupValues?.get(1)
                ?: entry.attr("id").removePrefix("entry-").takeIf { it.length >= 15 }
            if (fileId != null && (isVideoFile(title) || isSubtitleFile(title))) {
                val dl = "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
                out.add(RawDiscoveredFile(title, title, dl, emptyMap()))
            }
        }
        return out
    }

    // =========================================================================
    // 2) APPS SCRIPT BRIDGE OR CUSTOM JSON CATALOG
    // =========================================================================
    private fun scanJsonOrAppsScript(): List<PersonalCatalogItem> {
        val headers = buildAuthHeadersMap()
        val body = httpGet(prefs.serverUrl, headers) ?: return emptyList()
        val trimmed = body.trim()

        if (trimmed.startsWith("{")) {
            val obj = try { JSONObject(trimmed) } catch (_: Throwable) { return emptyList() }
            // Apps Script DriveBridge format: { source: "SupEren-DriveBridge-v1", accessToken: "...", files: [...] }
            val bridgeFiles = obj.optJSONArray("files")
            if (bridgeFiles != null) {
                val bearer = obj.optString("accessToken", "").trim()
                val fileHeaders = if (bearer.isNotEmpty()) mapOf("Authorization" to "Bearer $bearer") else emptyMap()
                val rawList = ArrayList<RawDiscoveredFile>()
                for (i in 0 until bridgeFiles.length()) {
                    val f = bridgeFiles.optJSONObject(i) ?: continue
                    val id = f.optString("id", "")
                    val name = f.optString("name", "")
                    val path = f.optString("path", name).ifBlank { name }
                    val directUrl = f.optString("url", "")
                    if (name.isBlank() || (!isVideoFile(name) && !isSubtitleFile(name))) continue
                    val finalUrl = when {
                        directUrl.startsWith("http") -> directUrl
                        id.isNotBlank() && bearer.isNotEmpty() ->
                            "https://www.googleapis.com/drive/v3/files/$id?alt=media&acknowledgeAbuse=true"
                        id.isNotBlank() ->
                            "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t"
                        else -> continue
                    }
                    rawList.add(RawDiscoveredFile(name = name, path = path, url = finalUrl, headers = fileHeaders))
                }
                return groupRawFilesIntoCatalog(rawList)
            }

            val itemsArr = obj.optJSONArray("items") ?: obj.optJSONArray("catalog")
            if (itemsArr != null) {
                return parseExplicitJsonCatalogArray(itemsArr, headers)
            }
        } else if (trimmed.startsWith("[")) {
            val arr = try { JSONArray(trimmed) } catch (_: Throwable) { return emptyList() }
            return parseExplicitJsonCatalogArray(arr, headers)
        }
        return emptyList()
    }

    private fun parseExplicitJsonCatalogArray(arr: JSONArray, defaultHeaders: Map<String, String>): List<PersonalCatalogItem> {
        val out = ArrayList<PersonalCatalogItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("title", o.optString("name", "")).trim()
            if (title.isBlank()) continue
            val poster = o.optString("poster", o.optString("posterUrl", "")).takeIf { it.startsWith("http") }
            val backdrop = o.optString("backdrop", "").takeIf { it.startsWith("http") }
            val plot = o.optString("plot", o.optString("overview", "")).takeIf { it.isNotBlank() }
            val year = o.optInt("year", 0).takeIf { it in 1900..2100 }

            val epsJson = o.optJSONArray("episodes")
            if (epsJson != null && epsJson.length() > 0) {
                val epEntries = ArrayList<SeriesEpisodeEntry>()
                for (j in 0 until epsJson.length()) {
                    val eo = epsJson.optJSONObject(j) ?: continue
                    val epUrl = eo.optString("url", "").trim()
                    if (!epUrl.startsWith("http")) continue
                    val sNum = eo.optInt("season", 1).coerceAtLeast(1)
                    val eNum = eo.optInt("episode", j + 1).coerceAtLeast(1)
                    val eTitle = eo.optString("title", "$eNum. Bölüm").ifBlank { "$eNum. Bölüm" }
                    val subs = parseJsonSubtitles(eo.optJSONArray("subtitles"), defaultHeaders)
                    epEntries.add(
                        SeriesEpisodeEntry(
                            season = sNum,
                            episode = eNum,
                            title = eTitle,
                            media = MediaStreamFile(
                                rawName = eTitle,
                                relativePath = eTitle,
                                streamUrl = epUrl,
                                headers = defaultHeaders,
                                qualityHint = inferQualityFromName(epUrl),
                                subtitles = subs
                            )
                        )
                    )
                }
                if (epEntries.isNotEmpty()) {
                    out.add(
                        PersonalCatalogItem.Series(
                            id = "json_series_${i}_${title.hashCode()}",
                            cleanTitle = title,
                            yearHint = year,
                            episodes = epEntries.sortedWith(compareBy({ it.season }, { it.episode })),
                            posterUrl = poster,
                            backdropUrl = backdrop,
                            plot = plot
                        )
                    )
                }
            } else {
                val url = o.optString("url", "").trim()
                if (url.startsWith("http")) {
                    val subs = parseJsonSubtitles(o.optJSONArray("subtitles"), defaultHeaders)
                    out.add(
                        PersonalCatalogItem.Movie(
                            id = "json_movie_${i}_${title.hashCode()}",
                            cleanTitle = title,
                            yearHint = year,
                            media = MediaStreamFile(
                                rawName = title,
                                relativePath = title,
                                streamUrl = url,
                                headers = defaultHeaders,
                                qualityHint = inferQualityFromName(title),
                                subtitles = subs
                            ),
                            posterUrl = poster,
                            backdropUrl = backdrop,
                            plot = plot
                        )
                    )
                }
            }
        }
        return out
    }

    private fun parseJsonSubtitles(arr: JSONArray?, headers: Map<String, String>): List<SubtitleTrack> {
        if (arr == null) return emptyList()
        val list = ArrayList<SubtitleTrack>()
        for (i in 0 until arr.length()) {
            val so = arr.optJSONObject(i) ?: continue
            val sUrl = so.optString("url", "").trim()
            if (sUrl.startsWith("http")) {
                val lang = so.optString("lang", "Türkçe").ifBlank { "Türkçe" }
                list.add(SubtitleTrack(lang, sUrl, headers))
            }
        }
        return list
    }

    // =========================================================================
    // 3) WEBDAV (PROPFIND) & HTTP AUTOINDEX (HTML <a href>)
    // =========================================================================
    private fun scanWebDavOrHttpIndex(): List<PersonalCatalogItem> {
        val baseUrl = normalizeDirUrl(prefs.serverUrl)
        if (!baseUrl.startsWith("http")) return emptyList()
        val headers = buildAuthHeadersMap()

        // If user pasted a direct single video link (.mp4/.mkv/.m3u8)
        val cleanPath = baseUrl.trimEnd('/').substringBefore('?')
        if (isVideoFile(cleanPath)) {
            val fileName = decodeUrlSegment(cleanPath.substringAfterLast('/'))
            val raw = listOf(RawDiscoveredFile(fileName, fileName, baseUrl.trimEnd('/'), headers))
            return groupRawFilesIntoCatalog(raw)
        }

        val collected = ArrayList<RawDiscoveredFile>()
        val visited = HashSet<String>()
        scanHttpOrWebDavRecursive(baseUrl, parentPath = "", depth = 0, headers = headers, visited = visited, out = collected)
        return groupRawFilesIntoCatalog(collected)
    }

    private fun scanHttpOrWebDavRecursive(
        dirUrl: String,
        parentPath: String,
        depth: Int,
        headers: Map<String, String>,
        visited: MutableSet<String>,
        out: MutableList<RawDiscoveredFile>
    ) {
        if (depth > 2 || out.size > 800 || !visited.add(dirUrl)) return

        // First try WebDAV PROPFIND (Depth: 1); fall back to HTTP GET HTML autoindex
        val entries = tryPropfindDirectory(dirUrl, headers) ?: tryHtmlAutoindexDirectory(dirUrl, headers) ?: return

        for ((entryName, entryUrl, isDirectory) in entries) {
            val relPath = if (parentPath.isEmpty()) entryName else "$parentPath/$entryName"
            if (isDirectory) {
                scanHttpOrWebDavRecursive(normalizeDirUrl(entryUrl), relPath, depth + 1, headers, visited, out)
            } else if (isVideoFile(entryName) || isSubtitleFile(entryName)) {
                out.add(RawDiscoveredFile(name = entryName, path = relPath, url = entryUrl, headers = headers))
            }
        }
    }

    private fun tryPropfindDirectory(dirUrl: String, headers: Map<String, String>): List<Triple<String, String, Boolean>>? {
        return try {
            val propBody = """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""
                .toRequestBody("application/xml; charset=utf-8".toMediaType())
            val reqBuilder = Request.Builder()
                .url(dirUrl)
                .method("PROPFIND", propBody)
                .header("Depth", "1")
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }

            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code != 207) return null
                val xml = resp.body?.string().orEmpty()
                val doc = Jsoup.parse(xml, "", org.jsoup.parser.Parser.xmlParser())
                val baseUri = URI(dirUrl)
                val basePathNorm = baseUri.rawPath.trimEnd('/')

                val results = ArrayList<Triple<String, String, Boolean>>()
                for (responseEl in doc.select("response, D|response, d|response")) {
                    val href = responseEl.selectFirst("href, D|href, d|href")?.text()?.trim().orEmpty()
                    if (href.isBlank()) continue
                    val resolvedUri = baseUri.resolve(href)
                    val itemPathNorm = resolvedUri.rawPath.trimEnd('/')
                    if (itemPathNorm.equals(basePathNorm, ignoreCase = true)) continue // skip self directory

                    val isCollection = responseEl.selectFirst("collection, D|collection, d|collection") != null || href.endsWith("/")
                    val rawSegment = itemPathNorm.substringAfterLast('/')
                    val decodedName = decodeUrlSegment(rawSegment)
                    if (decodedName.isBlank() || decodedName.startsWith(".")) continue
                    results.add(Triple(decodedName, resolvedUri.toString(), isCollection))
                }
                results
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun tryHtmlAutoindexDirectory(dirUrl: String, headers: Map<String, String>): List<Triple<String, String, Boolean>>? {
        val html = httpGet(dirUrl, headers) ?: return null
        return try {
            val baseUri = URI(dirUrl)
            val doc = Jsoup.parse(html, dirUrl)
            val results = ArrayList<Triple<String, String, Boolean>>()

            for (a in doc.select("a[href]")) {
                val rawHref = a.attr("href").trim()
                if (rawHref.isBlank() || rawHref.startsWith("?") || rawHref.startsWith("#") ||
                    rawHref == "../" || rawHref == ".." || rawHref == "/"
                ) continue

                val resolved = try { baseUri.resolve(rawHref) } catch (_: Throwable) { continue }
                // Stay on same host & under dirUrl
                if (!resolved.host.equals(baseUri.host, ignoreCase = true)) continue
                if (!resolved.rawPath.startsWith(baseUri.rawPath)) continue
                if (resolved.rawPath.trimEnd('/') == baseUri.rawPath.trimEnd('/')) continue

                val isDir = rawHref.endsWith("/")
                val seg = resolved.rawPath.trimEnd('/').substringAfterLast('/')
                val decodedName = decodeUrlSegment(seg)
                if (decodedName.isBlank() || decodedName.startsWith(".")) continue
                results.add(Triple(decodedName, resolved.toString(), isDir))
            }
            results.distinctBy { it.second }
        } catch (_: Throwable) {
            null
        }
    }

    // =========================================================================
    // FILE GROUPING: MOVIES, SERIES (SxxExx / FOLDER), & ADJACENT SUBTITLES
    // =========================================================================
    private fun groupRawFilesIntoCatalog(rawFiles: List<RawDiscoveredFile>): List<PersonalCatalogItem> {
        if (rawFiles.isEmpty()) return emptyList()

        val videos = rawFiles.filter { isVideoFile(it.name) }
        val subtitles = rawFiles.filter { isSubtitleFile(it.name) }
        if (videos.isEmpty()) return emptyList()

        // Index subtitles by parent directory for fast pairing
        val subsByDir = subtitles.groupBy { it.path.substringBeforeLast('/', "") }

        val movies = ArrayList<PersonalCatalogItem.Movie>()
        val seriesBuckets = LinkedHashMap<String, MutableList<Pair<String, SeriesEpisodeEntry>>>()
        val seriesYears = HashMap<String, Int?>()

        for ((idx, vf) in videos.withIndex()) {
            val dir = vf.path.substringBeforeLast('/', "")
            val baseStem = vf.name.substringBeforeLast('.')
            val matchedSubs = matchSubtitlesForVideo(baseStem, subsByDir[dir].orEmpty())

            val mediaFile = MediaStreamFile(
                rawName = vf.name,
                relativePath = vf.path,
                streamUrl = vf.url,
                headers = vf.headers,
                qualityHint = inferQualityFromName(vf.name),
                subtitles = matchedSubs
            )

            val epParse = parseSeriesAndEpisode(vf.name, vf.path)
            if (epParse != null) {
                val (seriesTitle, yearHint, seasonNum, epNum) = epParse
                val key = seriesTitle.lowercase(Locale.ROOT)
                val bucket = seriesBuckets.getOrPut(key) { ArrayList() }
                if (yearHint != null && seriesYears[key] == null) {
                    seriesYears[key] = yearHint
                }
                bucket.add(
                    seriesTitle to SeriesEpisodeEntry(
                        season = seasonNum,
                        episode = epNum,
                        title = "S${seasonNum} B${epNum} • ${cleanEpisodeSubtitle(baseStem)}",
                        media = mediaFile
                    )
                )
            } else {
                val (cleanMovieTitle, yearHint) = cleanMediaTitleAndYear(baseStem)
                movies.add(
                    PersonalCatalogItem.Movie(
                        id = "movie_${idx}_${vf.url.hashCode()}",
                        cleanTitle = cleanMovieTitle,
                        yearHint = yearHint,
                        media = mediaFile
                    )
                )
            }
        }

        val seriesList = seriesBuckets.entries.mapIndexed { sIdx, (key, pairs) ->
            val displayTitle = pairs.first().first
            val sortedEps = pairs.map { it.second }
                .sortedWith(compareBy({ it.season }, { it.episode }))
            PersonalCatalogItem.Series(
                id = "series_${sIdx}_${key.hashCode()}",
                cleanTitle = displayTitle,
                yearHint = seriesYears[key],
                episodes = sortedEps
            )
        }

        return seriesList + movies
    }

    private fun matchSubtitlesForVideo(videoStem: String, dirSubs: List<RawDiscoveredFile>): List<SubtitleTrack> {
        if (dirSubs.isEmpty()) return emptyList()
        val normVideo = videoStem.lowercase(Locale.ROOT)
        return dirSubs.mapNotNull { sub ->
            val subStem = sub.name.substringBeforeLast('.').lowercase(Locale.ROOT)
            if (subStem == normVideo || subStem.startsWith("$normVideo.") || subStem.startsWith("${normVideo}_") ||
                (dirSubs.size == 1 && subStem.length >= 2)
            ) {
                val suffix = subStem.removePrefix(normVideo).trim('.', '_', '-', ' ')
                val lang = when {
                    suffix.contains("tr") || suffix.contains("tur") -> "Türkçe"
                    suffix.contains("en") || suffix.contains("eng") -> "English"
                    suffix.isNotBlank() -> suffix.uppercase(Locale.ROOT)
                    else -> "Türkçe / Harici"
                }
                SubtitleTrack(langLabel = lang, url = sub.url, headers = sub.headers)
            } else null
        }
    }

    private data class EpisodeMatch(
        val seriesTitle: String,
        val yearHint: Int?,
        val season: Int,
        val episode: Int
    )

    private fun parseSeriesAndEpisode(fileName: String, fullPath: String): EpisodeMatch? {
        val stem = fileName.substringBeforeLast('.')
        // 1) Standard S01E02 / s1e2 / S01.E02 / S01_B02
        val sxe = Regex("""(?i)\bS(\d{1,2})[\s._-]*[EB](\d{1,3})\b""").find(stem)
            ?: Regex("""(?i)\b(\d{1,2})x(\d{1,3})\b""").find(stem)
            ?: Regex("""(?i)(\d{1,2})\.\s*Sezon\s*(\d{1,3})\.\s*B[öo]l[üu]m""").find(stem)

        val pathSegments = fullPath.split('/').filter { it.isNotBlank() }

        if (sxe != null) {
            val season = sxe.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val episode = sxe.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val prefixInFile = stem.substring(0, sxe.range.first)
            val (fromFile, yr1) = cleanMediaTitleAndYear(prefixInFile)
            if (fromFile.length >= 2) {
                return EpisodeMatch(fromFile, yr1, season, episode)
            }
            // Fallback to parent folder name (skipping "Season X / Sezon X")
            val seriesFolder = findSeriesFolderName(pathSegments)
            if (seriesFolder != null) {
                val (fromFolder, yr2) = cleanMediaTitleAndYear(seriesFolder)
                if (fromFolder.length >= 2) return EpisodeMatch(fromFolder, yr2, season, episode)
            }
        }

        // 2) Inside a "Season X / Sezon X" folder with "Episode 02 / Bölüm 2 / E02 / 02.mkv"
        if (pathSegments.size >= 2) {
            val parentFolder = pathSegments[pathSegments.size - 2]
            val seasonFolderMatch = Regex("""(?i)(?:season|sezon|s)\s*(\d{1,2})""").find(parentFolder)
            if (seasonFolderMatch != null && pathSegments.size >= 3) {
                val season = seasonFolderMatch.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val epNum = Regex("""(?i)(?:[eb]|ep|episode|b[öo]l[üu]m)\s*(\d{1,3})""").find(stem)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("""^(\d{1,3})\b""").find(stem.trim())?.groupValues?.get(1)?.toIntOrNull()
                if (epNum != null) {
                    val seriesFolder = pathSegments[pathSegments.size - 3]
                    val (cleanSeries, yr) = cleanMediaTitleAndYear(seriesFolder)
                    if (cleanSeries.length >= 2) {
                        return EpisodeMatch(cleanSeries, yr, season, epNum)
                    }
                }
            }
        }

        return null
    }

    private fun findSeriesFolderName(segments: List<String>): String? {
        if (segments.size < 2) return null
        for (i in (segments.size - 2) downTo 0) {
            val seg = segments[i]
            if (Regex("""(?i)^(season|sezon)\s*\d+$""").matches(seg.trim())) continue
            if (Regex("""(?i)^(diziler|series|tv|shows|filmler|movies)$""").matches(seg.trim())) continue
            return seg
        }
        return null
    }

    private fun cleanMediaTitleAndYear(raw: String): Pair<String, Int?> {
        val replaced = raw.replace('.', ' ').replace('_', ' ')
        val yearMatch = Regex("""\b((?:19|20)\d{2})\b""").find(replaced)
        val year = yearMatch?.groupValues?.get(1)?.toIntOrNull()

        var cut = if (yearMatch != null && yearMatch.range.first >= 2) {
            replaced.substring(0, yearMatch.range.first)
        } else {
            replaced
        }
        cut = TECH_NOISE_REGEX.replace(cut, " ")
        cut = cut.replace(Regex("""\[.*?]|\(.*?\)"""), " ")
        val finalTitle = cut.replace(Regex("""\s+"""), " ").trim().trim('-', ':', '|')
        return (if (finalTitle.length >= 2) finalTitle else raw.trim()) to year
    }

    private fun cleanEpisodeSubtitle(stem: String): String {
        val cleaned = TECH_NOISE_REGEX.replace(stem.replace('.', ' ').replace('_', ' '), " ")
            .replace(Regex("""\s+"""), " ").trim()
        return cleaned.take(48).ifBlank { stem }
    }

    private fun inferQualityFromName(name: String): Int {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            lower.contains("2160p") || lower.contains("4k") || lower.contains("uhd") -> 2160
            lower.contains("1440p") || lower.contains("2k") -> 1440
            lower.contains("1080p") || lower.contains("fhd") -> 1080
            lower.contains("720p") || lower.contains("hd") -> 720
            lower.contains("480p") -> 480
            else -> 1080
        }
    }

    private fun buildAuthHeadersMap(): Map<String, String> {
        val auth = prefs.buildBasicAuthHeader() ?: return emptyMap()
        return mapOf("Authorization" to auth)
    }

    private fun normalizeDirUrl(url: String): String {
        val t = url.trim()
        return if (t.endsWith("/")) t else "$t/"
    }

    private fun decodeUrlSegment(s: String): String {
        return try {
            URLDecoder.decode(s, "UTF-8")
        } catch (_: Throwable) {
            s
        }
    }

    private fun httpGet(url: String, headers: Map<String, String>): String? {
        return try {
            val b = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> b.header(k, v) }
            http.newCall(b.build()).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val CACHE_TTL_MS = 5 * 60_000L
        private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "m3u8", "avi", "mov", "m4v", "ts")
        private val SUB_EXTS = setOf("srt", "vtt", "ass", "ssa")
        private val TECH_NOISE_REGEX = Regex(
            """(?i)\b(2160p|1080p|720p|480p|4k|uhd|hdr|dv|web-dl|webrip|bluray|brrip|hdrip|x264|x265|h264|h265|hevc|10bit|aac|ac3|eac3|dts|atmos|dual|tr|eng|turkce|dublaj|altyazili)\b.*$"""
        )

        fun isVideoFile(name: String): Boolean {
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return ext in VIDEO_EXTS
        }

        fun isSubtitleFile(name: String): Boolean {
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return ext in SUB_EXTS
        }
    }
}
